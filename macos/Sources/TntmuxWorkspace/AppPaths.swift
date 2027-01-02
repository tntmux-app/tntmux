import Foundation
import TntmuxModel

/// Filesystem layout under `~/Library/Application Support/<AppName>/` for one [`BundleFlavor`].
///
/// Marks trust pins (`host_pins`) and local crash reports (`crashes/`) with
/// `isExcludedFromBackup = true` so trust decisions and diagnostics never sync to Time Machine or
/// iCloud backups.
public struct AppPaths: Sendable, Equatable {
    public let homeDir: URL
    public let appSupportDir: URL
    public let hostPinsFile: URL
    public let hostsFile: URL
    public let windowsFile: URL
    public let preferencesFile: URL
    public let crashesDir: URL
    public let userKnownHostsFile: URL
    public let userSshConfigFile: URL

    public init(appSupportDir: URL, homeDir: URL) {
        self.homeDir = homeDir
        self.appSupportDir = appSupportDir
        self.hostPinsFile = appSupportDir.appendingPathComponent("host_pins", isDirectory: false)
        self.hostsFile = appSupportDir.appendingPathComponent("hosts.json", isDirectory: false)
        self.windowsFile = appSupportDir.appendingPathComponent("windows.json", isDirectory: false)
        self.preferencesFile = appSupportDir.appendingPathComponent(
            "preferences.json",
            isDirectory: false
        )
        self.crashesDir = appSupportDir.appendingPathComponent("crashes", isDirectory: true)
        let sshDir = homeDir.appendingPathComponent(".ssh", isDirectory: true)
        self.userKnownHostsFile = sshDir.appendingPathComponent("known_hosts", isDirectory: false)
        self.userSshConfigFile = sshDir.appendingPathComponent("config", isDirectory: false)
    }

    /// Standard per-user macOS paths for `flavor`.
    public static func standard(flavor: BundleFlavor) -> AppPaths {
        let fm = FileManager.default
        let home = fm.homeDirectoryForCurrentUser
        let base =
            (try? fm.url(
                for: .applicationSupportDirectory,
                in: .userDomainMask,
                appropriateFor: nil,
                create: false
            )) ?? home.appendingPathComponent("Library/Application Support", isDirectory: true)
        let appDir = base.appendingPathComponent(
            flavor.appSupportDirectoryName,
            isDirectory: true
        )
        return AppPaths(appSupportDir: appDir, homeDir: home)
    }

    /// Ensures the support and crash directories exist and applies `isExcludedFromBackup = true`
    /// to backup-excluded storage (`crashes/` and, when present, `host_pins`).
    public func prepareStorage() throws {
        let fm = FileManager.default
        try fm.createDirectory(at: appSupportDir, withIntermediateDirectories: true)
        try fm.createDirectory(at: crashesDir, withIntermediateDirectories: true)
        try Self.excludeFromBackup(crashesDir)
        if fm.fileExists(atPath: hostPinsFile.path) {
            try Self.excludeFromBackup(hostPinsFile)
        }
    }

    /// Marks `url` as excluded from Time Machine and iCloud backups.
    public static func excludeFromBackup(_ url: URL) throws {
        var mutable = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try mutable.setResourceValues(values)
    }
}
