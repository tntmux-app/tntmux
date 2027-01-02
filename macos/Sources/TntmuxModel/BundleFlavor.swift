import Foundation

/// Side-by-side macOS app bundle flavor (`com.tntmux` release vs `com.tntmux.dev` development).
///
/// Release and development builds use separate bundle identifiers, `Application Support`
/// directories, and Keychain service namespaces so they never collide on disk.
public enum BundleFlavor: String, Sendable, Equatable, Codable {
    case release
    case dev

    /// Resolves the active flavor from a bundle identifier (defaulting to `.dev` when running
    /// unbundled via SwiftPM or tests).
    public static func from(bundleIdentifier: String?) -> BundleFlavor {
        switch bundleIdentifier {
        case "com.tntmux":
            return .release
        default:
            return .dev
        }
    }

    /// The macOS `CFBundleIdentifier` for this build flavor.
    public var bundleIdentifier: String {
        switch self {
        case .release: "com.tntmux"
        case .dev: "com.tntmux.dev"
        }
    }

    /// Human-readable application name shown in the menu bar, Dock, and `Application Support`.
    public var displayName: String {
        switch self {
        case .release: "TNTmux"
        case .dev: "TNTmux Dev"
        }
    }

    /// Subdirectory name under `~/Library/Application Support/`.
    public var appSupportDirectoryName: String {
        displayName
    }

    /// Keychain `kSecAttrService` namespace for SSH keys and passwords.
    public var keychainService: String {
        bundleIdentifier
    }

    /// Whether this macOS build displays an alpha prerelease marker in About and Support info.
    public var isAlpha: Bool {
        true
    }
}
