import Foundation
import TntmuxFFI

/// Authentication flavor matching Android's schema-1 `tntmux-config` enum values.
public enum AuthFlavor: String, Sendable, Equatable, Codable, CaseIterable {
    case tailscaleSsh = "TAILSCALE_SSH"
    case password = "PASSWORD"
    case sshKey = "SSH_KEY"
}

/// Window size-claiming policy on macOS (ADR 0010).
public enum WindowSizingPolicy: String, Sendable, Equatable, Codable, CaseIterable {
    /// Background hover (after debounce) or key-window focus claims size; maps to `ADAPTIVE`.
    case hoverAndFocus = "ADAPTIVE"
    /// Only key-window focus claims size.
    case focusOnly = "FOCUS_ONLY"
    /// Always claim size while visible.
    case alwaysPinned = "ALWAYS_PINNED"
}

/// How Option keys behave inside terminal views.
public enum OptionKeyBehavior: String, Sendable, Equatable, Codable, CaseIterable {
    /// Standard macOS Option composition (accented characters and symbols).
    case macOS
    /// Send `ESC`-prefixed Meta key sequences.
    case meta
}

/// A saved SSH host entry in the durable macOS host catalog.
///
/// Field names and defaults match Android's schema-1 `HostCatalog` so `tntmux-config` backups
/// round-trip across platforms; macOS-only fields (`socketName`, `identityAgent`) are optional.
public struct SavedHost: Identifiable, Sendable, Equatable, Codable {
    public static let reservedDeviceKeyId = "device"

    public var id: String
    public var displayName: String
    public var address: String
    public var port: UInt16
    public var user: String?
    public var authFlavor: AuthFlavor
    public var favorite: Bool
    public var passwordSaved: Bool
    public var barColor: String?
    /// Optional Keychain key identifier (never `"device"`, which is reserved for the device key).
    public var keyId: String?
    /// Optional tmux socket name (`-L`), empty for the default server.
    public var socketName: String
    /// Optional explicit SSH agent Unix socket path (for example, 1Password or Secretive) or
    /// `"none"` to suppress agent authentication.
    public var identityAgent: String?

    public init(
        id: String,
        displayName: String,
        address: String,
        port: UInt16 = 22,
        user: String? = nil,
        authFlavor: AuthFlavor = .tailscaleSsh,
        favorite: Bool = false,
        passwordSaved: Bool = false,
        barColor: String? = nil,
        keyId: String? = nil,
        socketName: String = "",
        identityAgent: String? = nil
    ) {
        self.id = id
        self.displayName = displayName
        self.address = address
        self.port = port
        self.user = user
        self.authFlavor = authFlavor
        self.favorite = favorite
        self.passwordSaved = passwordSaved
        self.barColor = barColor
        self.keyId = keyId
        self.socketName = socketName
        self.identityAgent = identityAgent
    }

    /// Converts this host entry into the FFI `HostConfig` passed to `TntmuxCore`.
    public func toCoreHostConfig() -> HostConfig {
        let trimmedUser = user?.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedKeyId: String? =
            authFlavor == .sshKey
            ? keyId.flatMap { raw -> String? in
                let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
                return trimmed == Self.reservedDeviceKeyId || trimmed.isEmpty ? nil : trimmed
            }
            : nil
        let passwordId: String? = authFlavor == .password ? id : nil
        let trimmedAgent = identityAgent?.trimmingCharacters(in: .whitespacesAndNewlines)
        return HostConfig(
            name: address.trimmingCharacters(in: .whitespacesAndNewlines),
            port: port == 0 ? 22 : port,
            user: trimmedUser?.isEmpty == true ? nil : trimmedUser,
            allowDeviceKey: authFlavor == .password,
            passwordId: passwordId,
            keyId: normalizedKeyId,
            identityAgent: trimmedAgent?.isEmpty == true ? nil : trimmedAgent
        )
    }

    private enum CodingKeys: String, CodingKey {
        case id, displayName, address, port, user, authFlavor
        case favorite, passwordSaved, barColor, keyId, socketName, identityAgent
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        displayName = try container.decode(String.self, forKey: .displayName)
        address = try container.decode(String.self, forKey: .address)
        port = try container.decodeIfPresent(UInt16.self, forKey: .port) ?? 22
        user = try container.decodeIfPresent(String.self, forKey: .user)
        authFlavor =
            try container.decodeIfPresent(AuthFlavor.self, forKey: .authFlavor) ?? .tailscaleSsh
        favorite = try container.decodeIfPresent(Bool.self, forKey: .favorite) ?? false
        passwordSaved = try container.decodeIfPresent(Bool.self, forKey: .passwordSaved) ?? false
        barColor = try container.decodeIfPresent(String.self, forKey: .barColor)
        keyId = try container.decodeIfPresent(String.self, forKey: .keyId)
        socketName = try container.decodeIfPresent(String.self, forKey: .socketName) ?? ""
        identityAgent = try container.decodeIfPresent(String.self, forKey: .identityAgent)
    }
}

/// Persisted standalone macOS window frame and tmux target for session restore.
public struct SavedOpenWindow: Identifiable, Sendable, Equatable, Codable {
    public var id: String
    public var hostId: String
    public var socketName: String
    public var sessionId: String
    public var sessionName: String
    public var windowId: UInt64
    public var windowName: String
    public var serverPid: UInt64?
    public var serverStarted: UInt64?
    public var sessionCreated: UInt64?
    public var frameX: Double
    public var frameY: Double
    public var frameWidth: Double
    public var frameHeight: Double
    public var fontSizePoints: Double

    public init(
        id: String,
        hostId: String,
        socketName: String = "",
        sessionId: String,
        sessionName: String,
        windowId: UInt64,
        windowName: String,
        serverPid: UInt64? = nil,
        serverStarted: UInt64? = nil,
        sessionCreated: UInt64? = nil,
        frameX: Double = 120,
        frameY: Double = 120,
        frameWidth: Double = 900,
        frameHeight: Double = 600,
        fontSizePoints: Double = 13.0
    ) {
        self.id = id
        self.hostId = hostId
        self.socketName = socketName
        self.sessionId = sessionId
        self.sessionName = sessionName
        self.windowId = windowId
        self.windowName = windowName
        self.serverPid = serverPid
        self.serverStarted = serverStarted
        self.sessionCreated = sessionCreated
        self.frameX = frameX
        self.frameY = frameY
        self.frameWidth = frameWidth
        self.frameHeight = frameHeight
        self.fontSizePoints = fontSizePoints
    }
}

/// User preferences persisted in `Application Support`.
public struct AppPreferences: Sendable, Equatable, Codable {
    public var sizingPolicy: WindowSizingPolicy
    public var hoverDebounceMillis: Int
    public var releaseGraceSeconds: Int
    public var capUnfocusedOutputTo30Fps: Bool
    public var defaultFontSizePoints: Double
    public var leftOptionBehavior: OptionKeyBehavior
    public var rightOptionBehavior: OptionKeyBehavior
    public var autoSendCrashReports: Bool

    public init(
        sizingPolicy: WindowSizingPolicy = .hoverAndFocus,
        hoverDebounceMillis: Int = 200,
        releaseGraceSeconds: Int = 10,
        capUnfocusedOutputTo30Fps: Bool = true,
        defaultFontSizePoints: Double = 13.0,
        leftOptionBehavior: OptionKeyBehavior = .meta,
        rightOptionBehavior: OptionKeyBehavior = .macOS,
        autoSendCrashReports: Bool = false
    ) {
        self.sizingPolicy = sizingPolicy
        self.hoverDebounceMillis = hoverDebounceMillis
        self.releaseGraceSeconds = releaseGraceSeconds
        self.capUnfocusedOutputTo30Fps = capUnfocusedOutputTo30Fps
        self.defaultFontSizePoints = defaultFontSizePoints
        self.leftOptionBehavior = leftOptionBehavior
        self.rightOptionBehavior = rightOptionBehavior
        self.autoSendCrashReports = autoSendCrashReports
    }

    private enum CodingKeys: String, CodingKey {
        case sizingPolicy, hoverDebounceMillis, releaseGraceSeconds
        case capUnfocusedOutputTo30Fps, defaultFontSizePoints
        case leftOptionBehavior, rightOptionBehavior, autoSendCrashReports
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sizingPolicy =
            try c.decodeIfPresent(WindowSizingPolicy.self, forKey: .sizingPolicy) ?? .hoverAndFocus
        hoverDebounceMillis =
            try c.decodeIfPresent(Int.self, forKey: .hoverDebounceMillis) ?? 200
        releaseGraceSeconds =
            try c.decodeIfPresent(Int.self, forKey: .releaseGraceSeconds) ?? 10
        capUnfocusedOutputTo30Fps =
            try c.decodeIfPresent(Bool.self, forKey: .capUnfocusedOutputTo30Fps) ?? true
        defaultFontSizePoints =
            try c.decodeIfPresent(Double.self, forKey: .defaultFontSizePoints) ?? 13.0
        leftOptionBehavior =
            try c.decodeIfPresent(OptionKeyBehavior.self, forKey: .leftOptionBehavior) ?? .meta
        rightOptionBehavior =
            try c.decodeIfPresent(OptionKeyBehavior.self, forKey: .rightOptionBehavior) ?? .macOS
        autoSendCrashReports =
            try c.decodeIfPresent(Bool.self, forKey: .autoSendCrashReports) ?? false
    }
}
