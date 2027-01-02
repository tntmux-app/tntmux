import Foundation
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import XCTest

private final class MockSentryTransport: SentryTransport, @unchecked Sendable {
    struct RequestRecord: Sendable {
        let url: URL
        let authHeader: String
        let envelopeBytes: Data
    }

    private let lock = NSLock()
    var nextResult: SentryUploadResult = .sent
    var requests: [RequestRecord] = []

    func post(endpointUrl: URL, authHeader: String, envelopeBytes: Data) async
        -> SentryUploadResult
    {
        lock.withLock {
            requests.append(
                RequestRecord(url: endpointUrl, authHeader: authHeader, envelopeBytes: envelopeBytes)
            )
            return nextResult
        }
    }
}

final class DiagnosticsAndSentryTests: XCTestCase {
    func testSanitizerRedactsPathsHostnamesIpsIpv6AndSecretMarkers() {
        let raw = """
            Crash at /Users/alice/src/secret/main.swift and /home/bob/work\u{007F}\u{0085}
            time 2027-01-02 03:04:05 loc src/screen.c:42:5 path rust::core::cafe::babe
            host sub.devbox.tail1234.ts.net ip 100.64.12.34 ipv6 fd7a:115c:a1e0::1 fe80::1234:abcd 2001:db8::1
            token TSKEY-AUTH-k123456-abcdef putty PuTTY-User-Key-File-2: ssh-rsa
            key ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIMockPublicKeyMaterial12345
            -----BEGIN OPENSSH PRIVATE KEY-----
            SECRETBYTES
            -----END OPENSSH PRIVATE KEY-----
            """
        let clean = DiagnosticsSanitizer.sanitize(raw)
        XCTAssertFalse(clean.contains("alice"))
        XCTAssertFalse(clean.contains("bob"))
        XCTAssertFalse(clean.contains("sub.devbox.tail1234.ts.net"))
        XCTAssertFalse(clean.contains("100.64.12.34"))
        XCTAssertFalse(clean.contains("fd7a:115c:a1e0"))
        XCTAssertFalse(clean.contains("fe80::1234"))
        XCTAssertFalse(clean.contains("2001:db8"))
        XCTAssertFalse(clean.contains("::1"))
        XCTAssertTrue(clean.contains("2027-01-02 03:04:05"))
        XCTAssertTrue(clean.contains("src/screen.c:42:5"))
        XCTAssertTrue(clean.contains("rust::core::cafe::babe"))
        XCTAssertTrue(clean.contains("ipv6 <ip> <ip> <ip>"))
        XCTAssertFalse(clean.contains("TSKEY-AUTH"))
        XCTAssertFalse(clean.contains("PuTTY-User-Key-File-2"))
        XCTAssertFalse(clean.contains("AAAAC3NzaC1lZDI1NTE5"))
        XCTAssertFalse(clean.contains("SECRETBYTES"))
        XCTAssertFalse(clean.unicodeScalars.contains { $0.value == 0x7F || $0.value == 0x85 })
        XCTAssertTrue(clean.contains("<home>"))
        XCTAssertTrue(clean.contains("<tailnet-host>"))
        XCTAssertTrue(clean.contains("<ip>"))
        XCTAssertTrue(clean.contains("<redacted-key>"))
        XCTAssertTrue(clean.contains("<redacted-pubkey>"))
        XCTAssertTrue(clean.contains("<redacted-pem>"))
    }

    func testCrashReportStoreBackupExclusionBudgetFittingAndPruning() throws {
        let tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-crashes-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmp) }

        let store = CrashReportStore(directoryURL: tmp)
        // A large 64-frame crash with 32 images must always fit inside maxReportBytes.
        let largeFrames = (0..<64).map { idx in
            CrashStackFrame(
                instructionAddr: String(format: "0x10000%04x", idx * 16),
                imageOffset: UInt64(idx * 16),
                imageName: "TNTmux",
                symbol: "tntmux_frame_\(idx)"
            )
        }
        let largeImages = (0..<32).map { idx in
            MachODebugImage(
                debugId: String(format: "%08X-1111-2222-3333-444455556666", idx),
                imageAddr: String(format: "0x100%06x", idx * 0x10000),
                imageSize: 65536,
                codeFile: "lib\(idx).dylib"
            )
        }
        for i in 0..<(CrashReportStore.maxReports + 4) {
            let record = CrashReportRecord(
                id: String(format: "crash-%02d", i),
                timestampIso8601: String(format: "2027-01-02T00:%02d:00Z", i),
                kind: "ips",
                appVersion: "0.3.0",
                buildNumber: "1001",
                summary: "panic at /Users/alice/file.rs:\(i)",
                traceText: String(repeating: "frame line \(i)\n", count: 800),
                frames: largeFrames,
                debugImages: largeImages
            )
            XCTAssertTrue(try store.saveIfAbsent(record))
        }

        let latestId = String(format: "crash-%02d", CrashReportStore.maxReports + 3)
        let listed = store.listReports()
        XCTAssertEqual(listed.count, CrashReportStore.maxReports)
        XCTAssertEqual(listed.first?.id, latestId)
        XCTAssertFalse(listed.first?.summary.contains("alice") ?? true)

        let dirValues = try tmp.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(dirValues.isExcludedFromBackup, true)

        try store.markSent(id: latestId)
        XCTAssertEqual(store.listReports().first?.sentToSentry, true)

        try store.deleteReport(id: latestId)
        XCTAssertEqual(store.listReports().count, CrashReportStore.maxReports - 1)

        try store.deleteAllReports()
        XCTAssertTrue(store.listReports().isEmpty)
    }

    func testDiagnosticReportsScannerNormalizesAppleTimestampPrioritizesImagesAndDoesNotReimportDeleted()
        throws
    {
        XCTAssertEqual(
            DiagnosticReportsScanner.normalizeTimestamp("2027-01-02 10:23:45.00 -0800"),
            "2027-01-02T18:23:45Z"
        )

        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-ips-\(UUID().uuidString)", isDirectory: true)
        let reportsDir = root.appendingPathComponent("DiagnosticReports", isDirectory: true)
        let storeDir = root.appendingPathComponent("crashes", isDirectory: true)
        try FileManager.default.createDirectory(at: reportsDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        // Build 80 usedImages so the crashing frame references index 75 (> 64).
        var imageJsonItems: [String] = []
        for idx in 0..<80 {
            let uuid = String(format: "%08x0000111122223333444455556666", idx)
            let name = idx == 75 ? "TargetLib" : "DummyLib\(idx)"
            imageJsonItems.append(
                """
                {"base":\(4_294_967_296 + idx * 65536),"size":65536,"uuid":"\(uuid)","path":"/Users/alice/libs/\(name)","name":"\(name)"}
                """
            )
        }
        let matchingIps = """
            {"app_name":"TNTmux Dev","timestamp":"2027-01-02 10:23:45.00 -0800","app_version":"0.3.0","build_version":"1042","bundleID":"com.tntmux.dev"}
            {
              "faultingThread": 0,
              "exception": { "type": "EXC_BAD_ACCESS", "signal": "SIGSEGV" },
              "usedImages": [\(imageJsonItems.joined(separator: ","))],
              "threads": [
                {
                  "frames": [
                    { "imageIndex": 75, "imageOffset": 4096, "symbol": "tntmux_crash_site" },
                    { "imageIndex": 0, "imageOffset": 256, "symbol": "main_entry" }
                  ]
                }
              ]
            }
            """
        let unrelatedIps = """
            {"app_name":"OtherApp","timestamp":"2027-01-02 10:25:00.00 -0800","bundleID":"com.other.app"}
            {"faultingThread":0,"threads":[]}
            """

        try matchingIps.write(
            to: reportsDir.appendingPathComponent("TNTmux-2027-01-02.ips"),
            atomically: true,
            encoding: .utf8
        )
        try unrelatedIps.write(
            to: reportsDir.appendingPathComponent("OtherApp-2027-01-02.ips"),
            atomically: true,
            encoding: .utf8
        )

        let store = CrashReportStore(directoryURL: storeDir)
        let firstCount = DiagnosticReportsScanner.scanAndImport(
            bundleIdentifier: "com.tntmux.dev",
            into: store,
            reportsDirectory: reportsDir
        )
        XCTAssertEqual(firstCount, 1)

        let stored = store.listReports()
        XCTAssertEqual(stored.count, 1)
        XCTAssertEqual(stored[0].timestampIso8601, "2027-01-02T18:23:45Z")
        XCTAssertEqual(stored[0].frames.count, 2)
        XCTAssertEqual(stored[0].frames[0].imageName, "TargetLib")
        XCTAssertTrue(stored[0].debugImages.contains { $0.codeFile == "TargetLib" })
        XCTAssertFalse(stored[0].traceText.contains("/Users/"))

        // Deleting the stored crash must NOT cause the next launch scan to re-import it.
        try store.deleteAllReports()
        XCTAssertTrue(store.listReports().isEmpty)
        let rescanAfterDelete = DiagnosticReportsScanner.scanAndImport(
            bundleIdentifier: "com.tntmux.dev",
            into: store,
            reportsDirectory: reportsDir
        )
        XCTAssertEqual(rescanAfterDelete, 0)
        XCTAssertTrue(store.listReports().isEmpty)
    }

    func testMachOImageCollectorCollectsCurrentProcessImages() {
        XCTAssertEqual(
            MachOImageCollector.formatMachOUuid("aabbccdd11223344556677889900aabb"),
            "AABBCCDD-1122-3344-5566-77889900AABB"
        )
        XCTAssertNil(MachOImageCollector.formatMachOUuid("not-a-uuid"))

        let images = MachOImageCollector.collectCurrentProcessImages(maxImages: 8)
        XCTAssertFalse(images.isEmpty)
        for img in images {
            XCTAssertEqual(img.type, "macho")
            XCTAssertEqual(img.debugId.count, 36)
            XCTAssertFalse(img.codeFile.contains("/"))
            XCTAssertTrue(img.imageAddr.hasPrefix("0x"))
        }
    }

    func testSentryDsnParsingAndStructuredSymbolicationEnvelope() async throws {
        let valid = try XCTUnwrap(
            SentryDsn.parse("https://abc123def456@o451261.ingest.de.sentry.io/999999")
        )
        XCTAssertEqual(
            valid.envelopeUrl?.absoluteString,
            "https://o451261.ingest.de.sentry.io/api/999999/envelope/"
        )
        XCTAssertTrue(valid.authHeader.contains("sentry_client=tntmux-macos/1.0"))
        XCTAssertTrue(valid.authHeader.contains("sentry_key=abc123def456"))

        XCTAssertNil(SentryDsn.parse("http://abc@sentry.io/123"))
        XCTAssertNil(SentryDsn.parse("https://abc@sentry.io/123?foo=bar"))
        XCTAssertNil(SentryDsn.parse("https://abc@sentry.io/123#frag"))
        XCTAssertNil(SentryDsn.parse("https://abc@sentry.io/notanumber"))
        XCTAssertNil(SentryDsn.parse("https://abc@sentry.io/../123"))

        let eventId = SentryClient.eventId(forCrashId: "crash-1")
        XCTAssertEqual(eventId.count, 32)
        let chars = Array(eventId)
        XCTAssertEqual(chars[12], "4")
        XCTAssertTrue(["8", "9", "a", "b"].contains(String(chars[16])))

        let transport = MockSentryTransport()
        let client = SentryClient(transport: transport)
        let report = CrashReportRecord(
            id: "crash-1",
            timestampIso8601: "2027-01-02 10:23:45.00 -0800",
            kind: "ips",
            appVersion: "0.3.0",
            buildNumber: "1050",
            summary: "macOS crash: EXC_BAD_ACCESS (SIGSEGV)",
            traceText: "crash path=/Users/secret/file",
            frames: [
                CrashStackFrame(
                    instructionAddr: "0x100001000",
                    imageOffset: 0x1000,
                    imageName: "TNTmux",
                    symbol: "inner_crash"
                ),
                CrashStackFrame(
                    instructionAddr: "0x100000100",
                    imageOffset: 0x100,
                    imageName: "TNTmux",
                    symbol: "outer_caller"
                ),
            ],
            debugImages: [
                MachODebugImage(
                    debugId: "01234567-89AB-CDEF-0123-456789ABCDEF",
                    imageAddr: "0x100000000",
                    imageSize: 65536,
                    codeFile: "TNTmux"
                )
            ]
        )

        let result = await client.send(
            dsn: valid,
            report: report,
            flavor: .release,
            osVersion: "15.2.0",
            automatic: false
        )
        XCTAssertEqual(result, .sent)
        XCTAssertEqual(transport.requests.count, 1)

        let envelopeText = try XCTUnwrap(
            String(data: transport.requests[0].envelopeBytes, encoding: .utf8)
        )
        let lines = envelopeText.split(separator: "\n").map(String.init)
        XCTAssertEqual(lines.count, 3)
        XCTAssertTrue(lines[0].contains(eventId))
        XCTAssertTrue(lines[1].contains(#""content_type":"application/json""#))

        let eventObj = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(lines[2].utf8)) as? [String: Any]
        )
        XCTAssertEqual(eventObj["platform"] as? String, "cocoa")
        XCTAssertEqual(eventObj["release"] as? String, "com.tntmux.macos@0.3.0+1050")
        XCTAssertEqual(eventObj["timestamp"] as? String, "2027-01-02T18:23:45Z")
        XCTAssertFalse(lines[2].contains("/Users/secret"))

        // Verify structured exception stacktrace frames are ordered oldest-first for Sentry.
        let exc = try XCTUnwrap(eventObj["exception"] as? [String: Any])
        let values = try XCTUnwrap(exc["values"] as? [[String: Any]])
        let stacktrace = try XCTUnwrap(values.first?["stacktrace"] as? [String: Any])
        let sentryFrames = try XCTUnwrap(stacktrace["frames"] as? [[String: Any]])
        XCTAssertEqual(sentryFrames.count, 2)
        XCTAssertEqual(sentryFrames[0]["instruction_addr"] as? String, "0x100000100")
        XCTAssertEqual(sentryFrames[1]["instruction_addr"] as? String, "0x100001000")

        transport.nextResult = .rateLimited(retryAfterSeconds: 45)
        let limited = await client.send(
            dsn: valid,
            report: report,
            flavor: .dev,
            osVersion: "15.2.0",
            automatic: true
        )
        XCTAssertEqual(limited, .rateLimited(retryAfterSeconds: 45))
    }

    func testDiagnosticListenerAndSupportReportBuilder() throws {
        let tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-diag-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmp) }

        let store = CrashReportStore(directoryURL: tmp)
        let listener = MacOSDiagnosticListener(
            store: store,
            appVersion: "0.3.0",
            buildNumber: "1050"
        )
        listener.onDiagnostic(message: "transport.warning host=/Users/alice/foo")
        XCTAssertEqual(store.listReports().count, 0)

        listener.onDiagnostic(
            message: "rust.panic thread=worker loc=crates/tntmux-ffi/src/lib.rs:42:5"
        )
        XCTAssertEqual(store.listReports().count, 1)
        XCTAssertEqual(store.listReports()[0].kind, "rust_panic")
        XCTAssertFalse(store.listReports()[0].debugImages.isEmpty)

        let energy = EnergySnapshot(
            instance: 7,
            takenUnixMs: 1_700_000_000_000,
            hosts: [
                EnergyHost(
                    host: "salted-abc",
                    connectionsOpened: 2,
                    liveConnections: 1,
                    dormantConnections: 0,
                    dormantMs: 5000,
                    kinds: [],
                    wireInActive: 4096,
                    wireInDormant: 0,
                    wireOutActive: 1024,
                    wireOutDormant: 0,
                    readsActive: 10,
                    readsDormant: 0,
                    payloadInActive: 3000,
                    payloadInDormant: 0,
                    windowAdjustIn: 1,
                    windowAdjustOut: 1,
                    keyExchanges: 1,
                    compressedKeyExchanges: 0,
                    quietProbes: 1,
                    resumeProbes: 0,
                    probesWhileInactive: 0,
                    quietProbeErrors: 0,
                    resumeProbeErrors: 0,
                    quietProbeTimeouts: 0,
                    resumeProbeTimeouts: 0,
                    probeRttBuckets: [],
                    connectFailures: []
                )
            ],
            dormantHours: [],
            notifications: [],
            ends: []
        )

        let setup = SupportReportBuilder.SetupSummary(
            savedHostCount: 3,
            tailscaleHostCount: 2,
            sshKeyHostCount: 1,
            passwordHostCount: 0,
            openWindowCount: 2,
            sizingPolicy: .hoverAndFocus,
            capUnfocused30Fps: true
        )

        let tier1Only = SupportReportBuilder.buildReport(
            flavor: .dev,
            appVersion: "0.3.0",
            buildNumber: "1050",
            osVersion: "15.2.0",
            energy: energy,
            recentWarnings: listener.recentWarnings(),
            storedCrashCount: 1,
            includeTier2Setup: false,
            setup: setup
        )
        XCTAssertTrue(tier1Only.contains("[Alpha]"))
        XCTAssertTrue(tier1Only.contains("OS: macOS 15.2.0"))
        XCTAssertTrue(tier1Only.contains("host=salted-abc"))
        XCTAssertTrue(tier1Only.contains("wireIn=4096"))
        XCTAssertFalse(tier1Only.contains("Setup summary"))
        XCTAssertFalse(tier1Only.contains("alice"))

        let withTier2 = SupportReportBuilder.buildReport(
            flavor: .release,
            appVersion: "0.3.0",
            buildNumber: "1050",
            osVersion: "15.2.0",
            energy: energy,
            recentWarnings: listener.recentWarnings(),
            storedCrashCount: 1,
            includeTier2Setup: true,
            setup: setup
        )
        XCTAssertTrue(withTier2.contains("Setup summary"))
        XCTAssertTrue(withTier2.contains("Saved hosts: 3"))
        XCTAssertTrue(withTier2.contains("Sizing policy: ADAPTIVE"))
    }
}
