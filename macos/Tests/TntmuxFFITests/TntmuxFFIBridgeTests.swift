import Foundation
import TntmuxFFI
import XCTest

final class TntmuxFFIBridgeTests: XCTestCase {
    func testVtCellStrideMatchesPackedLayout() {
        XCTAssertEqual(vtCellStride(), 80)
    }

    func testDesktopCoreLifecyclePinStoreAndEnergySnapshot() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-ffi-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let knownHosts = tempDir.appendingPathComponent("known_hosts")
        let pinFile = tempDir.appendingPathComponent("host_pins")
        let config = DesktopCoreConfig(
            knownHostsFiles: [knownHosts.path],
            hostPinsFile: pinFile.path,
            enableTailnetVerifier: false
        )
        let core = try TntmuxCore.newDesktop(config: config)
        defer { core.shutdown() }

        let generated = try generateEd25519Key(comment: "")
        let fingerprint = try publicKeyFingerprint(publicKey: generated.publicKey)
        XCTAssertTrue(fingerprint.hasPrefix("SHA256:"))

        let contact = HostKeyFirstContact(
            host: "example.internal",
            port: 2222,
            algorithm: "ssh-ed25519",
            fingerprintSha256: fingerprint,
            publicKeyOpenssh: generated.publicKey,
            knownOtherAlgorithms: []
        )
        let wrote = try core.acceptHostKey(contact: contact, pinnedOn: "2026-01-01")
        XCTAssertTrue(wrote)

        let pins = try core.listHostPins(host: "example.internal", port: 2222)
        XCTAssertEqual(pins.count, 1)
        XCTAssertEqual(pins[0].fingerprintSha256, fingerprint)
        XCTAssertEqual(pins[0].pinnedOn, "2026-01-01")

        try core.removeHostPin(pin: pins[0])
        XCTAssertTrue(try core.listHostPins(host: "example.internal", port: 2222).isEmpty)

        let energy = core.energySnapshot(salt: Data([1, 2, 3, 4]))
        XCTAssertEqual(energy.hosts.count, 0)
    }

    func testParseSshConfigReadsAliasesAndIdentityAgent() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-sshcfg-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let sshConfig = tempDir.appendingPathComponent("config")
        let body = """
            Host devbox
                HostName devbox.example.net
                User alice
                Port 2202
                IdentityAgent ~/Library/Group Containers/agent.sock
            """
        try body.write(to: sshConfig, atomically: true, encoding: .utf8)

        let hosts = try parseSshConfig(path: sshConfig.path, homeDir: "/Users/alice")
        XCTAssertEqual(hosts.count, 1)
        XCTAssertEqual(hosts[0].alias, "devbox")
        XCTAssertEqual(hosts[0].hostname, "devbox.example.net")
        XCTAssertEqual(hosts[0].user, "alice")
        XCTAssertEqual(hosts[0].port, 2202)
        XCTAssertEqual(
            hosts[0].identityAgent,
            "/Users/alice/Library/Group Containers/agent.sock"
        )
    }

    func testRefusedLoopbackConnectReturnsTypedError() throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-refused-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let core = try TntmuxCore.newDesktop(
            config: DesktopCoreConfig(
                knownHostsFiles: [],
                hostPinsFile: tempDir.appendingPathComponent("host_pins").path,
                enableTailnetVerifier: false
            )
        )
        defer { core.shutdown() }

        let host = HostConfig(
            name: "127.0.0.1",
            port: 1,
            user: "tester",
            allowDeviceKey: false,
            passwordId: nil,
            keyId: nil,
            identityAgent: "none"
        )
        XCTAssertThrowsError(try core.listSessions(host: host, socketName: "")) { error in
            guard case TntmuxError.Connect = error else {
                XCTFail("Expected TntmuxError.Connect, got \(error)")
                return
            }
        }
    }
}
