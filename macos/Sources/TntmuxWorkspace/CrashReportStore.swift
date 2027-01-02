import CryptoKit
import Foundation
import TntmuxFFI
import TntmuxModel

/// One structured crashing-thread stack frame persisted for Sentry Symbolicator.
public struct CrashStackFrame: Sendable, Equatable, Codable {
    /// Absolute instruction address (`0x...`) derived from `image.base + imageOffset`.
    public let instructionAddr: String
    /// Offset within the owning Mach-O image.
    public let imageOffset: UInt64
    /// Basename-only Mach-O image name.
    public let imageName: String
    /// Optional unsymbolicated or local symbol name.
    public let symbol: String?

    public init(
        instructionAddr: String,
        imageOffset: UInt64,
        imageName: String,
        symbol: String? = nil
    ) {
        self.instructionAddr = instructionAddr
        self.imageOffset = imageOffset
        self.imageName = imageName
        self.symbol = symbol
    }
}

/// One sanitized Tier 1 local crash record persisted under backup-excluded `crashes/`.
public struct CrashReportRecord: Identifiable, Sendable, Equatable, Codable {
    public let id: String
    /// Canonical UTC ISO-8601 timestamp (`YYYY-MM-DDTHH:MM:SSZ`).
    public let timestampIso8601: String
    /// `"ips"` for macOS DiagnosticReports or `"rust_panic"` for caught Rust panic summaries.
    public let kind: String
    public let appVersion: String
    public let buildNumber: String
    public let summary: String
    public let traceText: String
    public let frames: [CrashStackFrame]
    public let debugImages: [MachODebugImage]
    public var sentToSentry: Bool

    public init(
        id: String,
        timestampIso8601: String,
        kind: String,
        appVersion: String,
        buildNumber: String,
        summary: String,
        traceText: String,
        frames: [CrashStackFrame] = [],
        debugImages: [MachODebugImage] = [],
        sentToSentry: Bool = false
    ) {
        self.id = id
        self.timestampIso8601 = timestampIso8601
        self.kind = kind
        self.appVersion = appVersion
        self.buildNumber = buildNumber
        self.summary = summary
        self.traceText = traceText
        self.frames = frames
        self.debugImages = debugImages
        self.sentToSentry = sentToSentry
    }

    private enum CodingKeys: String, CodingKey {
        case id, timestampIso8601, kind, appVersion, buildNumber, summary, traceText
        case frames, debugImages, sentToSentry
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        timestampIso8601 = try c.decode(String.self, forKey: .timestampIso8601)
        kind = try c.decode(String.self, forKey: .kind)
        appVersion = try c.decode(String.self, forKey: .appVersion)
        buildNumber = try c.decode(String.self, forKey: .buildNumber)
        summary = try c.decode(String.self, forKey: .summary)
        traceText = try c.decode(String.self, forKey: .traceText)
        frames = try c.decodeIfPresent([CrashStackFrame].self, forKey: .frames) ?? []
        debugImages = try c.decodeIfPresent([MachODebugImage].self, forKey: .debugImages) ?? []
        sentToSentry = try c.decodeIfPresent(Bool.self, forKey: .sentToSentry) ?? false
    }
}

/// Bounded local storage for sanitized Tier 1 crash reports under `AppPaths.crashesDir`
/// (`isExcludedFromBackup = true`).
public final class CrashReportStore: @unchecked Sendable {
    public static let maxReports = 16
    public static let maxReportBytes = 64 * 1024
    public static let maxTotalBytes = 512 * 1024
    private static let maxSeenExternalIds = 256
    private static let seenIdsFilename = "seen_ips.json"

    public let directoryURL: URL
    private let lock = NSLock()

    public init(directoryURL: URL) {
        self.directoryURL = directoryURL
    }

    public func listReports() -> [CrashReportRecord] {
        lock.withLock { listReportsLocked() }
    }

    /// Returns `true` if `externalId` was previously imported (even if later deleted or pruned).
    public func hasSeenExternalId(_ externalId: String) -> Bool {
        lock.withLock { loadSeenExternalIdsLocked().contains(externalId) }
    }

    /// Persists `externalId` in the bounded backup-excluded `seen_ips.json` ring so deleted or
    /// pruned `.ips` files are never re-imported or re-uploaded on future launches.
    public func markExternalIdSeen(_ externalId: String) throws {
        try lock.withLock {
            try prepareDirectoryLocked()
            var ids = loadSeenExternalIdsLocked()
            if !ids.contains(externalId) {
                ids.append(externalId)
                if ids.count > Self.maxSeenExternalIds {
                    ids.removeFirst(ids.count - Self.maxSeenExternalIds)
                }
                let data = try JSONEncoder().encode(ids)
                let url = directoryURL.appendingPathComponent(Self.seenIdsFilename, isDirectory: false)
                try data.write(to: url, options: .atomic)
                try AppPaths.excludeFromBackup(url)
            }
        }
    }

    /// Saves `record` atomically, sanitizing text, fitting within `maxReportBytes`, and enforcing
    /// backup exclusion and count/byte caps. Returns `true` if newly stored or `false` if already
    /// stored.
    @discardableResult
    public func saveIfAbsent(_ record: CrashReportRecord) throws -> Bool {
        try lock.withLock {
            try prepareDirectoryLocked()
            let fileURL = fileURL(forId: record.id)
            if FileManager.default.fileExists(atPath: fileURL.path) {
                return false
            }
            let encoded = try encodeFittingBudget(record)
            try encoded.write(to: fileURL, options: .atomic)
            try AppPaths.excludeFromBackup(fileURL)
            pruneOverflowLocked()
            return true
        }
    }

    public func markSent(id: String) throws {
        try lock.withLock {
            let url = fileURL(forId: id)
            guard FileManager.default.fileExists(atPath: url.path) else { return }
            let data = try Data(contentsOf: url)
            var record = try JSONDecoder().decode(CrashReportRecord.self, from: data)
            record.sentToSentry = true
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.sortedKeys]
            let updated = try encoder.encode(record)
            try updated.write(to: url, options: .atomic)
            try AppPaths.excludeFromBackup(url)
        }
    }

    public func deleteReport(id: String) throws {
        try lock.withLock {
            let url = fileURL(forId: id)
            if FileManager.default.fileExists(atPath: url.path) {
                try FileManager.default.removeItem(at: url)
            }
        }
    }

    public func deleteAllReports() throws {
        try lock.withLock {
            let fm = FileManager.default
            guard
                let items = try? fm.contentsOfDirectory(
                    at: directoryURL,
                    includingPropertiesForKeys: nil
                )
            else { return }
            for url in items
            where url.pathExtension == "json" && url.lastPathComponent != Self.seenIdsFilename {
                try? fm.removeItem(at: url)
            }
        }
    }

    private func encodeFittingBudget(_ record: CrashReportRecord) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]

        var traceLimit = 20 * 1024
        var imageLimit = 32
        var frameLimit = 64

        for _ in 0..<6 {
            let sanitizedFrames = record.frames.prefix(frameLimit).map { frame in
                CrashStackFrame(
                    instructionAddr: frame.instructionAddr,
                    imageOffset: frame.imageOffset,
                    imageName: DiagnosticsSanitizer.sanitize(frame.imageName, maxChars: 128),
                    symbol: frame.symbol.map { DiagnosticsSanitizer.sanitize($0, maxChars: 256) }
                )
            }
            let sanitizedImages = record.debugImages.prefix(imageLimit).map { img in
                MachODebugImage(
                    type: img.type,
                    debugId: img.debugId,
                    imageAddr: img.imageAddr,
                    imageSize: img.imageSize,
                    codeFile: DiagnosticsSanitizer.sanitize(
                        URL(fileURLWithPath: img.codeFile).lastPathComponent,
                        maxChars: 128
                    )
                )
            }
            let candidate = CrashReportRecord(
                id: record.id,
                timestampIso8601: record.timestampIso8601,
                kind: record.kind,
                appVersion: record.appVersion,
                buildNumber: record.buildNumber,
                summary: DiagnosticsSanitizer.sanitize(record.summary, maxChars: 256),
                traceText: DiagnosticsSanitizer.sanitize(record.traceText, maxChars: traceLimit),
                frames: sanitizedFrames,
                debugImages: sanitizedImages,
                sentToSentry: record.sentToSentry
            )
            let data = try encoder.encode(candidate)
            if data.count <= Self.maxReportBytes {
                return data
            }
            traceLimit = max(1024, traceLimit / 2)
            imageLimit = max(8, imageLimit / 2)
            frameLimit = max(16, frameLimit / 2)
        }
        throw CocoaError(.fileWriteOutOfSpace)
    }

    private func fileURL(forId id: String) -> URL {
        let safe = id.filter {
            $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_")
        }
        let name = safe.isEmpty ? "crash" : String(safe.prefix(64))
        return directoryURL.appendingPathComponent("\(name).json", isDirectory: false)
    }

    private func prepareDirectoryLocked() throws {
        try FileManager.default.createDirectory(at: directoryURL, withIntermediateDirectories: true)
        try AppPaths.excludeFromBackup(directoryURL)
    }

    private func loadSeenExternalIdsLocked() -> [String] {
        let url = directoryURL.appendingPathComponent(Self.seenIdsFilename, isDirectory: false)
        guard let data = try? Data(contentsOf: url),
            let ids = try? JSONDecoder().decode([String].self, from: data)
        else { return [] }
        return ids
    }

    private func listReportsLocked() -> [CrashReportRecord] {
        guard
            let items = try? FileManager.default.contentsOfDirectory(
                at: directoryURL,
                includingPropertiesForKeys: nil
            )
        else { return [] }
        var loaded: [CrashReportRecord] = []
        for url in items
        where url.pathExtension == "json" && url.lastPathComponent != Self.seenIdsFilename {
            if let data = try? Data(contentsOf: url),
                data.count <= Self.maxReportBytes,
                let record = try? JSONDecoder().decode(CrashReportRecord.self, from: data)
            {
                loaded.append(record)
            }
        }
        return loaded.sorted { $0.timestampIso8601 > $1.timestampIso8601 }
    }

    private func pruneOverflowLocked() {
        var reports = listReportsLocked()
        while reports.count > Self.maxReports {
            if let oldest = reports.popLast() {
                try? FileManager.default.removeItem(at: fileURL(forId: oldest.id))
            }
        }
        var totalBytes = reports.reduce(0) { acc, rec in
            let size =
                (try? FileManager.default.attributesOfItem(atPath: fileURL(forId: rec.id).path)[
                    .size
                ] as? Int) ?? 0
            return acc + size
        }
        while totalBytes > Self.maxTotalBytes, let oldest = reports.popLast() {
            let path = fileURL(forId: oldest.id).path
            let size =
                (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? Int) ?? 0
            try? FileManager.default.removeItem(atPath: path)
            totalBytes = max(0, totalBytes - size)
        }
    }
}

/// Scans `~/Library/Logs/DiagnosticReports/*.ips` for recent macOS Apple JSON crash reports
/// matching `bundleIdentifier`, strips Tier 2 paths/hostnames, and stores sanitized Tier 1 records.
public enum DiagnosticReportsScanner {
    public static var defaultReportsDirectory: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Logs/DiagnosticReports", isDirectory: true)
    }

    /// Normalizes Apple `.ips` timestamps (such as `"2027-01-02 10:23:45.00 -0800"`) or ISO-8601
    /// strings into canonical UTC RFC-3339 `"YYYY-MM-DDTHH:MM:SSZ"`.
    public static func normalizeTimestamp(_ raw: String?, fallback: Date = Date()) -> String {
        let utcOut = ISO8601DateFormatter()
        utcOut.formatOptions = [.withInternetDateTime]
        utcOut.timeZone = TimeZone(secondsFromGMT: 0)

        guard let raw = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return utcOut.string(from: fallback)
        }

        let isoFrac = ISO8601DateFormatter()
        isoFrac.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        if let date = isoFrac.date(from: raw) ?? utcOut.date(from: raw) {
            return utcOut.string(from: date)
        }

        let appleFormats = [
            "yyyy-MM-dd HH:mm:ss.SSSS Z",
            "yyyy-MM-dd HH:mm:ss.SSS Z",
            "yyyy-MM-dd HH:mm:ss.SS Z",
            "yyyy-MM-dd HH:mm:ss Z",
            "yyyy-MM-dd HH:mm:ss.SSSS XXXX",
            "yyyy-MM-dd HH:mm:ss.SS XXXX",
            "yyyy-MM-dd HH:mm:ss XXXX",
        ]
        let parser = DateFormatter()
        parser.locale = Locale(identifier: "en_US_POSIX")
        for fmt in appleFormats {
            parser.dateFormat = fmt
            if let date = parser.date(from: raw) {
                return utcOut.string(from: date)
            }
        }
        return utcOut.string(from: fallback)
    }

    /// Scans `reportsDirectory` and imports up to `maxFilesToInspect` unseen matching `.ips` files.
    @discardableResult
    public static func scanAndImport(
        bundleIdentifier: String,
        into store: CrashReportStore,
        reportsDirectory: URL = defaultReportsDirectory,
        maxFilesToInspect: Int = 32
    ) -> Int {
        let fm = FileManager.default
        guard
            let urls = try? fm.contentsOfDirectory(
                at: reportsDirectory,
                includingPropertiesForKeys: [.contentModificationDateKey, .fileSizeKey],
                options: [.skipsHiddenFiles]
            )
        else { return 0 }

        let ipsFiles =
            urls
            .filter { $0.pathExtension.lowercased() == "ips" }
            .sorted { lhs, rhs in
                let d1 =
                    (try? lhs.resourceValues(forKeys: [.contentModificationDateKey])
                        .contentModificationDate) ?? .distantPast
                let d2 =
                    (try? rhs.resourceValues(forKeys: [.contentModificationDateKey])
                        .contentModificationDate) ?? .distantPast
                return d1 > d2
            }
            .prefix(maxFilesToInspect)

        var imported = 0
        for fileURL in ipsFiles {
            let crashId = stableCrashId(forFilename: fileURL.lastPathComponent)
            if store.hasSeenExternalId(crashId) { continue }

            let fileSize =
                (try? fileURL.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            guard fileSize > 0, fileSize <= 2 * 1024 * 1024 else { continue }
            guard let rawData = try? Data(contentsOf: fileURL),
                let record = parseIpsReport(
                    data: rawData,
                    filename: fileURL.lastPathComponent,
                    expectedBundleId: bundleIdentifier
                )
            else { continue }
            if let added = try? store.saveIfAbsent(record) {
                try? store.markExternalIdSeen(record.id)
                if added {
                    imported += 1
                }
            }
        }
        return imported
    }

    public static func stableCrashId(forFilename filename: String) -> String {
        let idDigest = SHA256.hash(data: Data("ips:\(filename)".utf8))
        return "ips-" + idDigest.prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    /// Parses one Apple `.ips` two-document JSON file (header JSON line + payload JSON body).
    public static func parseIpsReport(
        data: Data,
        filename: String,
        expectedBundleId: String
    ) -> CrashReportRecord? {
        guard let text = String(data: data, encoding: .utf8) else { return nil }
        guard let newlineIdx = text.firstIndex(of: "\n") else { return nil }
        let headerLine = String(text[..<newlineIdx])
        let bodyText = String(text[text.index(after: newlineIdx)...])

        guard let headerData = headerLine.data(using: .utf8),
            let header = try? JSONSerialization.jsonObject(with: headerData) as? [String: Any],
            let bodyData = bodyText.data(using: .utf8),
            let body = try? JSONSerialization.jsonObject(with: bodyData) as? [String: Any]
        else { return nil }

        let headerBundleId = header["bundleID"] as? String
        let bodyBundleId = (body["bundleInfo"] as? [String: Any])?["CFBundleIdentifier"] as? String
        let actualBundleId = headerBundleId ?? bodyBundleId
        guard actualBundleId == expectedBundleId else { return nil }

        let appVersion =
            (header["app_version"] as? String)
            ?? ((body["bundleInfo"] as? [String: Any])?["CFBundleShortVersionString"] as? String)
            ?? "0.0.1"
        let buildNumber =
            (header["build_version"] as? String)
            ?? ((body["bundleInfo"] as? [String: Any])?["CFBundleVersion"] as? String)
            ?? "1"
        let rawTimestamp = (header["timestamp"] as? String) ?? (body["captureTime"] as? String)
        let timestamp = normalizeTimestamp(rawTimestamp)

        let exception = body["exception"] as? [String: Any]
        let excType = (exception?["type"] as? String) ?? "EXC_CRASH"
        let excSignal = (exception?["signal"] as? String) ?? ""
        let summary =
            excSignal.isEmpty ? "macOS crash: \(excType)" : "macOS crash: \(excType) (\(excSignal))"

        // Parse all Mach-O usedImages indexed by their `.ips` table index.
        var allImagesByIndex: [Int: (base: UInt64, image: MachODebugImage)] = [:]
        var imageNamesByIndex: [Int: String] = [:]
        if let usedImages = body["usedImages"] as? [[String: Any]] {
            for (idx, img) in usedImages.enumerated() {
                let rawCandidate =
                    (img["name"] as? String)
                    ?? (img["path"] as? String)
                    ?? "unknown"
                let baseOnly = URL(fileURLWithPath: rawCandidate).lastPathComponent
                let safeName = DiagnosticsSanitizer.sanitize(baseOnly, maxChars: 128)
                imageNamesByIndex[idx] = safeName
                guard let uuidRaw = img["uuid"] as? String,
                    let debugId = MachOImageCollector.formatMachOUuid(uuidRaw)
                else { continue }
                let baseVal = (img["base"] as? NSNumber)?.uint64Value ?? 0
                let sizeVal = (img["size"] as? NSNumber)?.uint64Value ?? 0
                let parsed = MachODebugImage(
                    type: "macho",
                    debugId: debugId,
                    imageAddr: String(format: "0x%llx", baseVal),
                    imageSize: sizeVal,
                    codeFile: safeName
                )
                allImagesByIndex[idx] = (base: baseVal, image: parsed)
            }
        }

        // Extract crashing thread frames and record which image indices they reference.
        var traceLines: [String] = [summary]
        var structuredFrames: [CrashStackFrame] = []
        var referencedImageIndices: [Int] = []
        var seenRefImages = Set<Int>()
        let faultIndex = (body["faultingThread"] as? Int) ?? 0
        if let threads = body["threads"] as? [[String: Any]],
            faultIndex >= 0 && faultIndex < threads.count,
            let frames = threads[faultIndex]["frames"] as? [[String: Any]]
        {
            for (frameIdx, frame) in frames.prefix(64).enumerated() {
                let imgIdx = (frame["imageIndex"] as? Int) ?? -1
                if imgIdx >= 0 && seenRefImages.insert(imgIdx).inserted {
                    referencedImageIndices.append(imgIdx)
                }
                let imgName = imageNamesByIndex[imgIdx] ?? "unknown"
                let offset = (frame["imageOffset"] as? NSNumber)?.uint64Value ?? 0
                let imageBase = allImagesByIndex[imgIdx]?.base ?? 0
                let instructionAddr = String(format: "0x%llx", imageBase &+ offset)
                let symbol = (frame["symbol"] as? String).map {
                    DiagnosticsSanitizer.sanitize($0, maxChars: 256)
                }

                structuredFrames.append(
                    CrashStackFrame(
                        instructionAddr: instructionAddr,
                        imageOffset: offset,
                        imageName: imgName,
                        symbol: symbol
                    )
                )

                if let symbol {
                    traceLines.append(
                        String(format: "#%02d %@ +0x%llx %@", frameIdx, imgName, offset, symbol)
                    )
                } else {
                    traceLines.append(
                        String(format: "#%02d %@ +0x%llx", frameIdx, imgName, offset)
                    )
                }
            }
        }

        // Prioritize Mach-O images referenced by crashing frames (plus image 0) so Sentry
        // Symbolicator always receives the exact UUIDs needed even when 400+ images are loaded.
        var prioritizedImages: [MachODebugImage] = []
        var addedIndices = Set<Int>()
        for idx in referencedImageIndices {
            if let entry = allImagesByIndex[idx], addedIndices.insert(idx).inserted {
                prioritizedImages.append(entry.image)
            }
        }
        if let mainImg = allImagesByIndex[0], addedIndices.insert(0).inserted {
            prioritizedImages.append(mainImg.image)
        }
        for idx in allImagesByIndex.keys.sorted() {
            if prioritizedImages.count >= 32 { break }
            if let entry = allImagesByIndex[idx], addedIndices.insert(idx).inserted {
                prioritizedImages.append(entry.image)
            }
        }

        return CrashReportRecord(
            id: stableCrashId(forFilename: filename),
            timestampIso8601: timestamp,
            kind: "ips",
            appVersion: appVersion,
            buildNumber: buildNumber,
            summary: DiagnosticsSanitizer.sanitize(summary, maxChars: 256),
            traceText: DiagnosticsSanitizer.sanitize(
                traceLines.joined(separator: "\n"),
                maxChars: 20 * 1024
            ),
            frames: structuredFrames,
            debugImages: Array(prioritizedImages.prefix(32)),
            sentToSentry: false
        )
    }
}

/// UniFFI [`DiagnosticListener`] capturing Rust warnings in a bounded ring and persisting
/// sanitized `rust.panic` summaries directly into [`CrashReportStore`].
public final class MacOSDiagnosticListener: DiagnosticListener, @unchecked Sendable {
    public static let maxWarnings = 128

    private let store: CrashReportStore
    private let appVersion: String
    private let buildNumber: String
    private let lock = NSLock()
    private var warnings: [String] = []

    public init(store: CrashReportStore, appVersion: String, buildNumber: String) {
        self.store = store
        self.appVersion = appVersion
        self.buildNumber = buildNumber
    }

    public func recentWarnings() -> [String] {
        lock.withLock { warnings }
    }

    public func onDiagnostic(message: String) {
        let sanitized = DiagnosticsSanitizer.sanitize(message, maxChars: 512)
        lock.withLock {
            if warnings.count >= Self.maxWarnings {
                warnings.removeFirst()
            }
            warnings.append(sanitized)
        }

        if sanitized.hasPrefix("rust.panic") {
            let now = DiagnosticReportsScanner.normalizeTimestamp(nil)
            let digest = SHA256.hash(data: Data("panic:\(now):\(sanitized)".utf8))
            let crashId = "panic-" + digest.prefix(8).map { String(format: "%02x", $0) }.joined()
            let images = MachOImageCollector.collectCurrentProcessImages(maxImages: 32)
            let record = CrashReportRecord(
                id: crashId,
                timestampIso8601: now,
                kind: "rust_panic",
                appVersion: appVersion,
                buildNumber: buildNumber,
                summary: String(sanitized.prefix(200)),
                traceText: sanitized,
                frames: [],
                debugImages: images,
                sentToSentry: false
            )
            _ = try? store.saveIfAbsent(record)
        }
    }
}
