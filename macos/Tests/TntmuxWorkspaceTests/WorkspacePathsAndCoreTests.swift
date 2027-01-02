import Foundation
import TntmuxFFI
import TntmuxModel
import TntmuxWorkspace
import XCTest

final class WorkspacePathsAndCoreTests: XCTestCase {
    func testPrepareStorageMarksCrashesAndHostPinsExcludedFromBackup() throws {
        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-ws-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempRoot, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let paths = AppPaths(
            appSupportDir: tempRoot.appendingPathComponent("TNTmux Dev", isDirectory: true),
            homeDir: tempRoot.appendingPathComponent("home", isDirectory: true)
        )
        let service = try DesktopCoreService(paths: paths, enableTailnetVerifier: false)
        defer { service.shutdown() }

        let crashesValues = try paths.crashesDir.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(crashesValues.isExcludedFromBackup, true)

        let key = try generateEd25519Key(comment: "ws-pin-test")
        let fp = try publicKeyFingerprint(publicKey: key.publicKey)
        let contact = HostKeyFirstContact(
            host: "box.example.net",
            port: 22,
            algorithm: "ssh-ed25519",
            fingerprintSha256: fp,
            publicKeyOpenssh: key.publicKey,
            knownOtherAlgorithms: []
        )
        XCTAssertTrue(try service.acceptHostKey(contact, pinnedOn: "2026-01-02"))

        let pinValues = try paths.hostPinsFile.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(pinValues.isExcludedFromBackup, true)

        let pins = try service.listHostPins(host: "box.example.net", port: 22)
        XCTAssertEqual(pins.count, 1)
        try service.removeHostPin(pins[0])
        XCTAssertTrue(try service.listHostPins(host: "box.example.net", port: 22).isEmpty)
        let pinValuesAfterRemove = try paths.hostPinsFile.resourceValues(
            forKeys: [.isExcludedFromBackupKey]
        )
        XCTAssertEqual(pinValuesAfterRemove.isExcludedFromBackup, true)
    }

    func testLoadSshConfigHostsUsesPathsHomeDirByDefault() throws {
        let tempRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("tntmux-ws-ssh-\(UUID().uuidString)", isDirectory: true)
        let fakeHome = tempRoot.appendingPathComponent("home", isDirectory: true)
        let sshDir = fakeHome.appendingPathComponent(".ssh", isDirectory: true)
        try FileManager.default.createDirectory(at: sshDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempRoot) }

        let sshConfig = sshDir.appendingPathComponent("config")
        try """
            Host appbox
                HostName appbox.internal
                IdentityAgent ~/agent.sock
            """.write(to: sshConfig, atomically: true, encoding: .utf8)

        let paths = AppPaths(
            appSupportDir: tempRoot.appendingPathComponent("TNTmux Dev", isDirectory: true),
            homeDir: fakeHome
        )
        let service = try DesktopCoreService(paths: paths, enableTailnetVerifier: false)
        defer { service.shutdown() }

        let aliases = try service.loadSshConfigHosts()
        XCTAssertEqual(aliases.count, 1)
        XCTAssertEqual(aliases[0].alias, "appbox")
        XCTAssertEqual(
            aliases[0].identityAgent,
            fakeHome.appendingPathComponent("agent.sock").path
        )
    }
}
