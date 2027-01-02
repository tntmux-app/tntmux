import Foundation
import TntmuxFFI
import TntmuxModel

/// Owns the desktop [`TntmuxCore`] instance and wires its `ChainVerifier` and storage layout.
public final class DesktopCoreService: Sendable {
    public let paths: AppPaths
    public let core: TntmuxCore

    public init(paths: AppPaths, enableTailnetVerifier: Bool = true) throws {
        self.paths = paths
        try paths.prepareStorage()
        let config = DesktopCoreConfig(
            knownHostsFiles: [paths.userKnownHostsFile.path],
            hostPinsFile: paths.hostPinsFile.path,
            enableTailnetVerifier: enableTailnetVerifier
        )
        self.core = try TntmuxCore.newDesktop(config: config)
    }

    /// Pins a verified first-contact host key and ensures the pin file stays excluded from backups.
    public func acceptHostKey(_ contact: HostKeyFirstContact, pinnedOn: String) throws -> Bool {
        let written = try core.acceptHostKey(contact: contact, pinnedOn: pinnedOn)
        try ensureHostPinsExcludedFromBackup()
        return written
    }

    /// Lists writable app-owned pins for `host` and `port`.
    public func listHostPins(host: String, port: UInt16) throws -> [HostPin] {
        try core.listHostPins(host: host, port: port)
    }

    /// Removes one exact app-owned pin and re-applies backup exclusion after atomic file rename.
    public func removeHostPin(_ pin: HostPin) throws {
        try core.removeHostPin(pin: pin)
        try ensureHostPinsExcludedFromBackup()
    }

    /// Reads concrete host aliases from `~/.ssh/config` read-only.
    public func loadSshConfigHosts(homeDir: URL? = nil) throws -> [SshConfigHostRecord] {
        let home = homeDir ?? paths.homeDir
        return try parseSshConfig(path: paths.userSshConfigFile.path, homeDir: home.path)
    }

    /// Installs the credential source used by `RusshTransport` during SSH authentication.
    public func setCredentialSource(_ source: CredentialSource) {
        core.setCredentialSource(source: source)
    }

    /// Reads in-memory energy counters with hosts salted by `salt` (no I/O, safe after shutdown).
    public func energySnapshot(salt: Data) -> EnergySnapshot {
        core.energySnapshot(salt: salt)
    }

    /// Suspends every active session and SSH connection (for example on macOS system sleep) while
    /// keeping the core usable for fast reconnection after wake.
    public func suspend() throws {
        try core.suspend()
    }

    /// Cleanly drains every session and stops the Rust runtime.
    public func shutdown() {
        core.shutdown()
    }

    private func ensureHostPinsExcludedFromBackup() throws {
        if FileManager.default.fileExists(atPath: paths.hostPinsFile.path) {
            try AppPaths.excludeFromBackup(paths.hostPinsFile)
        }
    }
}
