import CryptoKit
import Foundation

/// Format & validation constants matching Android's `ConfigBackup.kt` and `ConfigBackupCodec.kt`.
public enum ConfigBackupConstants {
    public static let format = "tntmux-config"
    public static let schema = 1
    public static let hostCatalogSchema = 1
    public static let workspaceSchema = 3
    public static let preferencesSchema = 1
    public static let maxBackupBytes = 2 * 1024 * 1024
    public static let maxIdLength = 128
    public static let maxDisplayNameLength = 80
    public static let maxAddressLength = 253
    public static let maxUserLength = 64
    public static let maxSavedNameLength = 160
}

/// Typed validation and decoding failures for cross-platform `tntmux-config` backups.
public enum ConfigBackupError: Error, Sendable, Equatable {
    case tooLarge
    case invalidUtf8
    case malformedJson
    case unsupportedFormat
    case unsupportedSchema
    case invalidHosts(String)
    case invalidWorkspace(String)
    case invalidPreferences(String)
}

/// How an imported backup combines with local hosts, windows, and preferences.
public enum BackupImportMode: String, Sendable, Equatable, CaseIterable {
    case merge
    case replace
}

/// Cross-platform Android `SessionTargetIdentity` record inside `workspace.tiles`.
public struct BackupSessionIdentity: Sendable, Equatable, Codable {
    public var serverPid: UInt64
    public var serverStarted: UInt64
    public var sessionCreated: UInt64

    public init(serverPid: UInt64, serverStarted: UInt64, sessionCreated: UInt64) {
        self.serverPid = serverPid
        self.serverStarted = serverStarted
        self.sessionCreated = sessionCreated
    }
}

/// Cross-platform Android `TileRect` record inside `workspace.tiles`.
public struct BackupTileRect: Sendable, Equatable, Codable {
    public var x: Double
    public var y: Double
    public var width: Double
    public var height: Double

    public init(x: Double, y: Double, width: Double, height: Double) {
        self.x = x
        self.y = y
        self.width = width
        self.height = height
    }
}

/// Cross-platform Android `SavedTile` subset inside `workspace.tiles` (`workspace.schema == 3`).
public struct BackupTile: Sendable, Equatable, Codable {
    public var id: String
    public var hostId: String
    public var hostFingerprint: String
    public var sessionId: UInt64
    public var identity: BackupSessionIdentity
    public var windowId: UInt64?
    public var bounds: BackupTileRect?
    public var sessionName: String?
    public var windowName: String?

    public init(
        id: String,
        hostId: String,
        hostFingerprint: String,
        sessionId: UInt64,
        identity: BackupSessionIdentity,
        windowId: UInt64? = nil,
        bounds: BackupTileRect? = nil,
        sessionName: String? = nil,
        windowName: String? = nil
    ) {
        self.id = id
        self.hostId = hostId
        self.hostFingerprint = hostFingerprint
        self.sessionId = sessionId
        self.identity = identity
        self.windowId = windowId
        self.bounds = bounds
        self.sessionName = sessionName
        self.windowName = windowName
    }
}

/// Cross-platform `workspace` section (`schema == 3`).
public struct BackupWorkspaceDocument: Sendable, Equatable, Codable {
    public var schema: Int
    public var tiles: [BackupTile]
    public var autoResume: Bool
    /// Additive macOS-specific open windows ignored by Android's `ignoreUnknownKeys`.
    public var macosWindows: [SavedOpenWindow]?

    public init(
        schema: Int = ConfigBackupConstants.workspaceSchema,
        tiles: [BackupTile] = [],
        autoResume: Bool = true,
        macosWindows: [SavedOpenWindow]? = nil
    ) {
        self.schema = schema
        self.tiles = tiles
        self.autoResume = autoResume
        self.macosWindows = macosWindows
    }

    private enum CodingKeys: String, CodingKey {
        case schema, tiles, autoResume, macosWindows
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        schema = try c.decode(Int.self, forKey: .schema)
        tiles = try c.decodeIfPresent([BackupTile].self, forKey: .tiles) ?? []
        autoResume = try c.decodeIfPresent(Bool.self, forKey: .autoResume) ?? true
        macosWindows = try c.decodeIfPresent([SavedOpenWindow].self, forKey: .macosWindows)
    }
}

/// Cross-platform `windowSizing` object inside `preferences`.
public struct BackupWindowSizing: Sendable, Equatable, Codable {
    public var mode: WindowSizingPolicy
    public var minViewportAreaPercent: Int
    public var offscreenReleaseSeconds: Int

    public init(
        mode: WindowSizingPolicy = .hoverAndFocus,
        minViewportAreaPercent: Int = 50,
        offscreenReleaseSeconds: Int = 120
    ) {
        self.mode = mode
        self.minViewportAreaPercent = minViewportAreaPercent
        self.offscreenReleaseSeconds = offscreenReleaseSeconds
    }

    private enum CodingKeys: String, CodingKey {
        case mode, minViewportAreaPercent, offscreenReleaseSeconds
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        mode = try c.decodeIfPresent(WindowSizingPolicy.self, forKey: .mode) ?? .hoverAndFocus
        minViewportAreaPercent =
            try c.decodeIfPresent(Int.self, forKey: .minViewportAreaPercent) ?? 50
        offscreenReleaseSeconds =
            try c.decodeIfPresent(Int.self, forKey: .offscreenReleaseSeconds) ?? 120
    }
}

/// Cross-platform `preferences` section (`schema == 1`) with additive optional macOS fields.
public struct BackupPreferencesDocument: Sendable, Equatable, Codable {
    public var schema: Int
    public var limitOutputFrameRate: Bool
    public var windowSizing: BackupWindowSizing
    public var autoSendCrashReports: Bool
    public var macosHoverDebounceMillis: Int?
    public var macosReleaseGraceSeconds: Int?
    public var macosDefaultFontSizePoints: Double?
    public var macosLeftOptionBehavior: OptionKeyBehavior?
    public var macosRightOptionBehavior: OptionKeyBehavior?

    public init(
        schema: Int = ConfigBackupConstants.preferencesSchema,
        limitOutputFrameRate: Bool = false,
        windowSizing: BackupWindowSizing = BackupWindowSizing(),
        autoSendCrashReports: Bool = false,
        macosHoverDebounceMillis: Int? = nil,
        macosReleaseGraceSeconds: Int? = nil,
        macosDefaultFontSizePoints: Double? = nil,
        macosLeftOptionBehavior: OptionKeyBehavior? = nil,
        macosRightOptionBehavior: OptionKeyBehavior? = nil
    ) {
        self.schema = schema
        self.limitOutputFrameRate = limitOutputFrameRate
        self.windowSizing = windowSizing
        self.autoSendCrashReports = autoSendCrashReports
        self.macosHoverDebounceMillis = macosHoverDebounceMillis
        self.macosReleaseGraceSeconds = macosReleaseGraceSeconds
        self.macosDefaultFontSizePoints = macosDefaultFontSizePoints
        self.macosLeftOptionBehavior = macosLeftOptionBehavior
        self.macosRightOptionBehavior = macosRightOptionBehavior
    }

    private enum CodingKeys: String, CodingKey {
        case schema, limitOutputFrameRate, windowSizing, autoSendCrashReports
        case macosHoverDebounceMillis, macosReleaseGraceSeconds, macosDefaultFontSizePoints
        case macosLeftOptionBehavior, macosRightOptionBehavior
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        schema = try c.decode(Int.self, forKey: .schema)
        limitOutputFrameRate =
            try c.decodeIfPresent(Bool.self, forKey: .limitOutputFrameRate) ?? false
        windowSizing =
            try c.decodeIfPresent(BackupWindowSizing.self, forKey: .windowSizing)
            ?? BackupWindowSizing()
        autoSendCrashReports =
            try c.decodeIfPresent(Bool.self, forKey: .autoSendCrashReports) ?? false
        macosHoverDebounceMillis = try c.decodeIfPresent(Int.self, forKey: .macosHoverDebounceMillis)
        macosReleaseGraceSeconds = try c.decodeIfPresent(Int.self, forKey: .macosReleaseGraceSeconds)
        macosDefaultFontSizePoints = try c.decodeIfPresent(
            Double.self,
            forKey: .macosDefaultFontSizePoints
        )
        macosLeftOptionBehavior = try c.decodeIfPresent(
            OptionKeyBehavior.self,
            forKey: .macosLeftOptionBehavior
        )
        macosRightOptionBehavior = try c.decodeIfPresent(
            OptionKeyBehavior.self,
            forKey: .macosRightOptionBehavior
        )
    }

    public func toAppPreferences(autoSendCrashReports: Bool) -> AppPreferences {
        AppPreferences(
            sizingPolicy: windowSizing.mode,
            hoverDebounceMillis: min(max(macosHoverDebounceMillis ?? 200, 0), 5000),
            releaseGraceSeconds: min(max(macosReleaseGraceSeconds ?? 10, 0), 600),
            capUnfocusedOutputTo30Fps: limitOutputFrameRate,
            defaultFontSizePoints: min(max(macosDefaultFontSizePoints ?? 13.0, 8.0), 48.0),
            leftOptionBehavior: macosLeftOptionBehavior ?? .meta,
            rightOptionBehavior: macosRightOptionBehavior ?? .macOS,
            autoSendCrashReports: autoSendCrashReports
        )
    }
}

/// Top-level portable `tntmux-config` JSON schema-1 document compatible with Android.
public struct ConfigBackupDocument: Sendable, Equatable, Codable {
    public var format: String
    public var schema: Int
    public var hosts: HostCatalogDocument
    public var workspace: BackupWorkspaceDocument
    public var preferences: BackupPreferencesDocument

    public init(
        format: String = ConfigBackupConstants.format,
        schema: Int = ConfigBackupConstants.schema,
        hosts: HostCatalogDocument = HostCatalogDocument(),
        workspace: BackupWorkspaceDocument = BackupWorkspaceDocument(),
        preferences: BackupPreferencesDocument = BackupPreferencesDocument()
    ) {
        self.format = format
        self.schema = schema
        self.hosts = hosts
        self.workspace = workspace
        self.preferences = preferences
    }
}

/// Summary counts displayed in the macOS import confirmation UI.
public struct ConfigBackupSummary: Sendable, Equatable {
    public let hostCount: Int
    public let windowCount: Int
    public let passwordHostCount: Int
    public let sshKeyHostCount: Int
}

/// Planned non-secret import result produced by [`ConfigBackupCodec.planImport`].
public struct ConfigBackupImportResult: Sendable, Equatable {
    public let hosts: [SavedHost]
    public let windows: [SavedOpenWindow]
    public let preferences: AppPreferences
    public let remappedPasswordHostIds: [String: String]
}

extension SavedHost {
    /// Computes the exact 7-field SHA-256 `hostFingerprint` matching Android's
    /// `SavedHost.connectionFingerprint()`.
    ///
    /// Covers UTF-8 JSON array `[id, address, port.toString(), user, authFlavor.name, keyId,
    /// passwordSaved.toString()]` in fixed order with `null` for nil optional fields.
    public func connectionFingerprint() -> String {
        let fields: [String?] = [
            id,
            address,
            String(port),
            user,
            authFlavor.rawValue,
            keyId,
            passwordSaved ? "true" : "false",
        ]
        let jsonArray = Self.encodeJsonStringArray(fields)
        let digest = SHA256.hash(data: Data(jsonArray.utf8))
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    private static func encodeJsonStringArray(_ values: [String?]) -> String {
        var out = "["
        for (idx, val) in values.enumerated() {
            if idx > 0 { out.append(",") }
            guard let str = val else {
                out.append("null")
                continue
            }
            out.append("\"")
            for scalar in str.unicodeScalars {
                switch scalar.value {
                case 0x22: out.append("\\\"")
                case 0x5C: out.append("\\\\")
                case 0x08: out.append("\\b")
                case 0x0C: out.append("\\f")
                case 0x0A: out.append("\\n")
                case 0x0D: out.append("\\r")
                case 0x09: out.append("\\t")
                case 0x00...0x1F:
                    out.append(String(format: "\\u%04x", scalar.value))
                default:
                    out.unicodeScalars.append(scalar)
                }
            }
            out.append("\"")
        }
        out.append("]")
        return out
    }
}

/// Encodes, validates, decodes, and plans safe imports of cross-platform `tntmux-config` JSON
/// backups (schema 1) compatible with Android TNTmux.
public enum ConfigBackupCodec {
    private struct HostConnectionKey: Hashable {
        let addressLower: String
        let port: UInt16
        let user: String?
    }

    private struct TileOwnerKey: Hashable {
        let hostId: String
        let serverPid: UInt64
        let serverStarted: UInt64
        let sessionId: UInt64
        let windowId: UInt64
    }

    /// Exports non-secret hosts, open windows, and preferences as pretty-printed UTF-8 JSON
    /// satisfying Android's strict `HostValidator` and `CollectionCodec` rules.
    public static func encode(
        hosts: [SavedHost],
        windows: [SavedOpenWindow],
        preferences: AppPreferences,
        defaultUser: String? = NSUserName()
    ) throws -> Data {
        let canonicalHosts = try validateAndCanonicalizeHostsForExport(
            hosts,
            defaultUser: defaultUser
        )
        let hostsById = Dictionary(uniqueKeysWithValues: canonicalHosts.map { ($0.id, $0) })

        var exportedTiles: [BackupTile] = []
        var exportedMacWindows: [SavedOpenWindow] = []
        var seenTileIds = Set<String>()
        var seenOwners = Set<TileOwnerKey>()

        for win in windows {
            guard let host = hostsById[win.hostId] else { continue }
            let cleanWin = sanitizeWindowGeometry(win)
            exportedMacWindows.append(cleanWin)

            if let numericSession = parseNumericSessionId(cleanWin.sessionId),
                let pid = cleanWin.serverPid,
                let started = cleanWin.serverStarted,
                let created = cleanWin.sessionCreated
            {
                let trimmedId = cleanWin.id.trimmingCharacters(in: .whitespacesAndNewlines)
                let tileId =
                    (!trimmedId.isEmpty && trimmedId.count <= ConfigBackupConstants.maxIdLength
                        && isDisplaySafe(trimmedId) && !trimmedId.contains(where: \.isWhitespace)
                        && !seenTileIds.contains(trimmedId))
                    ? trimmedId
                    : UUID().uuidString.lowercased()
                let ownerKey = TileOwnerKey(
                    hostId: host.id,
                    serverPid: pid,
                    serverStarted: started,
                    sessionId: numericSession,
                    windowId: cleanWin.windowId
                )
                guard seenTileIds.insert(tileId).inserted, seenOwners.insert(ownerKey).inserted
                else { continue }

                exportedTiles.append(
                    BackupTile(
                        id: tileId,
                        hostId: host.id,
                        hostFingerprint: host.connectionFingerprint(),
                        sessionId: numericSession,
                        identity: BackupSessionIdentity(
                            serverPid: pid,
                            serverStarted: started,
                            sessionCreated: created
                        ),
                        windowId: cleanWin.windowId,
                        bounds: clampAndroidTileRect(
                            x: cleanWin.frameX,
                            y: cleanWin.frameY,
                            width: cleanWin.frameWidth,
                            height: cleanWin.frameHeight
                        ),
                        sessionName: rememberedSafeName(cleanWin.sessionName),
                        windowName: rememberedSafeName(cleanWin.windowName)
                    )
                )
            }
        }

        let backupPrefs = BackupPreferencesDocument(
            schema: ConfigBackupConstants.preferencesSchema,
            limitOutputFrameRate: preferences.capUnfocusedOutputTo30Fps,
            windowSizing: BackupWindowSizing(mode: preferences.sizingPolicy),
            autoSendCrashReports: false,
            macosHoverDebounceMillis: preferences.hoverDebounceMillis,
            macosReleaseGraceSeconds: preferences.releaseGraceSeconds,
            macosDefaultFontSizePoints: preferences.defaultFontSizePoints,
            macosLeftOptionBehavior: preferences.leftOptionBehavior,
            macosRightOptionBehavior: preferences.rightOptionBehavior
        )

        let doc = ConfigBackupDocument(
            format: ConfigBackupConstants.format,
            schema: ConfigBackupConstants.schema,
            hosts: HostCatalogDocument(
                schema: ConfigBackupConstants.hostCatalogSchema,
                hosts: canonicalHosts
            ),
            workspace: BackupWorkspaceDocument(
                schema: ConfigBackupConstants.workspaceSchema,
                tiles: exportedTiles,
                autoResume: true,
                macosWindows: exportedMacWindows
            ),
            preferences: backupPrefs
        )

        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        let data = try encoder.encode(doc)
        guard data.count <= ConfigBackupConstants.maxBackupBytes else {
            throw ConfigBackupError.tooLarge
        }
        return data
    }

    /// Strictly decodes and validates a `tntmux-config` JSON schema-1 payload from Android or macOS.
    public static func decode(_ bytes: Data) throws -> ConfigBackupDocument {
        guard bytes.count <= ConfigBackupConstants.maxBackupBytes else {
            throw ConfigBackupError.tooLarge
        }
        guard String(data: bytes, encoding: .utf8) != nil else {
            throw ConfigBackupError.invalidUtf8
        }

        let rawObj: [String: Any]
        do {
            guard let parsed = try JSONSerialization.jsonObject(with: bytes) as? [String: Any] else {
                throw ConfigBackupError.malformedJson
            }
            rawObj = parsed
        } catch let err as ConfigBackupError {
            throw err
        } catch {
            throw ConfigBackupError.malformedJson
        }

        guard let format = rawObj["format"] as? String,
            format == ConfigBackupConstants.format
        else {
            throw ConfigBackupError.unsupportedFormat
        }
        guard let schemaNum = rawObj["schema"] as? NSNumber,
            !(CFGetTypeID(schemaNum) == CFBooleanGetTypeID()),
            schemaNum.doubleValue == Double(schemaNum.intValue),
            schemaNum.intValue == ConfigBackupConstants.schema
        else {
            throw ConfigBackupError.unsupportedSchema
        }

        let doc: ConfigBackupDocument
        do {
            doc = try JSONDecoder().decode(ConfigBackupDocument.self, from: bytes)
        } catch {
            throw ConfigBackupError.malformedJson
        }

        guard doc.hosts.schema == ConfigBackupConstants.hostCatalogSchema else {
            throw ConfigBackupError.invalidHosts("Unsupported host catalog schema")
        }
        guard doc.workspace.schema == ConfigBackupConstants.workspaceSchema else {
            throw ConfigBackupError.invalidWorkspace("Unsupported workspace schema")
        }
        guard doc.preferences.schema == ConfigBackupConstants.preferencesSchema else {
            throw ConfigBackupError.invalidPreferences("Unsupported preferences schema")
        }

        _ = try validateDecodedHosts(doc.hosts.hosts)
        return doc
    }

    /// Summarizes decoded backup contents for the confirmation dialog.
    public static func summarize(_ doc: ConfigBackupDocument) -> ConfigBackupSummary {
        let winCount = doc.workspace.macosWindows?.count ?? doc.workspace.tiles.count
        return ConfigBackupSummary(
            hostCount: doc.hosts.hosts.count,
            windowCount: winCount,
            passwordHostCount: doc.hosts.hosts.filter { $0.authFlavor == .password }.count,
            sshKeyHostCount: doc.hosts.hosts.filter { $0.authFlavor == .sshKey }.count
        )
    }

    /// Plans a safe Merge or Replace import honoring Android's safety rules:
    /// - Rejects `keyId == "device"`.
    /// - Remaps imported `PASSWORD` host IDs unless replacing an existing host with the exact same
    ///   ID, connection target, and `PASSWORD` flavor so imported hosts never inherit another host's
    ///   Keychain password.
    /// - In `.replace` mode, also remaps non-`PASSWORD` hosts colliding with an existing host ID
    ///   that had a different connection target or auth flavor so orphaned Keychain entries cannot
    ///   re-attach.
    /// - In `.merge` mode, preserves customized local macOS preferences (only adopting imported
    ///   preferences when local preferences are still defaults, ignoring `autoSendCrashReports`) and
    ///   always preserves local `autoSendCrashReports`. In `.replace` mode, resets
    ///   `autoSendCrashReports` to `false`.
    /// - Deduplicates `SavedOpenWindow.id` so `OpenWindowStore` never drops colliding windows.
    public static func planImport(
        _ doc: ConfigBackupDocument,
        mode: BackupImportMode,
        existingHosts: [SavedHost],
        existingWindows: [SavedOpenWindow],
        existingPreferences: AppPreferences,
        idGenerator: () -> String = { UUID().uuidString.lowercased() }
    ) throws -> ConfigBackupImportResult {
        let validatedImported = try validateDecodedHosts(doc.hosts.hosts)
        let existingById = Dictionary(uniqueKeysWithValues: existingHosts.map { ($0.id, $0) })

        var idRemap: [String: String] = [:]
        var remappedPasswordIds: [String: String] = [:]
        var preparedImportedHosts: [SavedHost] = []

        var usedNewIds = Set(existingHosts.map(\.id))
        for host in validatedImported {
            usedNewIds.insert(host.id)
        }

        func nextUniqueId() -> String {
            var candidate = idGenerator()
            var attempts = 0
            while usedNewIds.contains(candidate) && attempts < 32 {
                candidate = UUID().uuidString.lowercased()
                attempts += 1
            }
            usedNewIds.insert(candidate)
            return candidate
        }

        for var host in validatedImported {
            let originalId = host.id
            if host.authFlavor == .password {
                let preservesSameExisting =
                    mode == .replace
                    && existingById[originalId].map { existing in
                        existing.authFlavor == .password
                            && connectionKey(for: existing) == connectionKey(for: host)
                    } == true

                if preservesSameExisting {
                    host.passwordSaved = existingById[originalId]?.passwordSaved ?? false
                } else {
                    let freshId = nextUniqueId()
                    host.id = freshId
                    host.passwordSaved = false
                    idRemap[originalId] = freshId
                    remappedPasswordIds[originalId] = freshId
                }
            } else if mode == .replace,
                let existing = existingById[originalId],
                existing.authFlavor != host.authFlavor
                    || connectionKey(for: existing) != connectionKey(for: host)
            {
                let freshId = nextUniqueId()
                host.id = freshId
                idRemap[originalId] = freshId
            }
            preparedImportedHosts.append(host)
        }

        let importedWindows = extractWindows(from: doc, originalHosts: validatedImported)
            .map { win -> SavedOpenWindow in
                var copy = win
                if let newHostId = idRemap[win.hostId] {
                    copy.hostId = newHostId
                }
                return copy
            }

        let finalHosts: [SavedHost]
        let finalWindows: [SavedOpenWindow]
        let finalPreferences: AppPreferences

        switch mode {
        case .replace:
            finalHosts = preparedImportedHosts
            let validHostIds = Set(finalHosts.map(\.id))
            finalWindows = deduplicateWindowIds(
                importedWindows.filter { validHostIds.contains($0.hostId) },
                existingIds: [],
                idGenerator: idGenerator
            )
            // Replace mode always resets automatic crash reporting off.
            finalPreferences = doc.preferences.toAppPreferences(autoSendCrashReports: false)

        case .merge:
            var mergedHosts = existingHosts
            var existingIds = Set(existingHosts.map(\.id))
            var mergedHostIdMap: [String: String] = [:]

            for var host in preparedImportedHosts {
                let key = connectionKey(for: host)
                if let existingMatch = mergedHosts.first(where: { connectionKey(for: $0) == key }) {
                    mergedHostIdMap[host.id] = existingMatch.id
                    // Drop remapped-password tracking if this imported host merged onto an existing
                    // host rather than creating a new entry.
                    remappedPasswordIds = remappedPasswordIds.filter { $0.value != host.id }
                    continue
                }
                if existingIds.contains(host.id) {
                    let freshId = nextUniqueId()
                    mergedHostIdMap[host.id] = freshId
                    host.id = freshId
                }
                existingIds.insert(host.id)
                mergedHosts.append(host)
            }

            var mergedWindows = existingWindows
            var existingWindowIds = Set(existingWindows.map(\.id))
            var existingWindowTargets = Set(
                existingWindows.map { "\($0.hostId)|\($0.socketName)|\($0.sessionId)|\($0.windowId)" }
            )
            let validHostIds = Set(mergedHosts.map(\.id))
            for var win in importedWindows {
                if let mapped = mergedHostIdMap[win.hostId] {
                    win.hostId = mapped
                }
                guard validHostIds.contains(win.hostId) else { continue }
                let target = "\(win.hostId)|\(win.socketName)|\(win.sessionId)|\(win.windowId)"
                if existingWindowTargets.insert(target).inserted {
                    if win.id.isEmpty || existingWindowIds.contains(win.id) {
                        var freshWinId = idGenerator()
                        var attempts = 0
                        while existingWindowIds.contains(freshWinId) && attempts < 32 {
                            freshWinId = UUID().uuidString.lowercased()
                            attempts += 1
                        }
                        win.id = freshWinId
                    }
                    existingWindowIds.insert(win.id)
                    mergedWindows.append(win)
                }
            }

            finalHosts = mergedHosts
            finalWindows = mergedWindows
            // Match Android's mergePreferences: preserve customized local preferences and always
            // keep local `autoSendCrashReports`.
            finalPreferences = mergePreferences(
                existing: existingPreferences,
                imported: doc.preferences
            )
        }

        return ConfigBackupImportResult(
            hosts: finalHosts,
            windows: finalWindows,
            preferences: finalPreferences,
            remappedPasswordHostIds: remappedPasswordIds
        )
    }

    private static func mergePreferences(
        existing: AppPreferences,
        imported: BackupPreferencesDocument
    ) -> AppPreferences {
        let baseline = AppPreferences(autoSendCrashReports: existing.autoSendCrashReports)
        if existing == baseline {
            return imported.toAppPreferences(autoSendCrashReports: existing.autoSendCrashReports)
        }
        return existing
    }

    private static func deduplicateWindowIds(
        _ windows: [SavedOpenWindow],
        existingIds: Set<String>,
        idGenerator: () -> String
    ) -> [SavedOpenWindow] {
        var seen = existingIds
        var result: [SavedOpenWindow] = []
        result.reserveCapacity(windows.count)
        for var win in windows {
            if win.id.isEmpty || !seen.insert(win.id).inserted {
                var fresh = idGenerator()
                var attempts = 0
                while seen.contains(fresh) && attempts < 32 {
                    fresh = UUID().uuidString.lowercased()
                    attempts += 1
                }
                seen.insert(fresh)
                win.id = fresh
            }
            result.append(win)
        }
        return result
    }

    private static func validateAndCanonicalizeHostsForExport(
        _ hosts: [SavedHost],
        defaultUser: String?
    ) throws -> [SavedHost] {
        guard hosts.count <= JsonStorageLimits.maxHostsCount else {
            throw ConfigBackupError.invalidHosts("Too many hosts")
        }
        let fallbackUser = defaultUser?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .nilIfEmpty
            .flatMap { isValidUsername($0) ? $0 : nil }

        var canonical: [SavedHost] = []
        for var host in hosts {
            host.id = host.id.trimmingCharacters(in: .whitespacesAndNewlines)
            host.displayName = host.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
            if host.displayName.isEmpty {
                host.displayName = host.address.trimmingCharacters(in: .whitespacesAndNewlines)
            }
            if host.displayName.count > ConfigBackupConstants.maxDisplayNameLength {
                host.displayName = String(
                    host.displayName.prefix(ConfigBackupConstants.maxDisplayNameLength)
                )
            }
            host.address = try normalizeAddressForExport(host.address)

            let trimmedUser = host.user?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty
            if let user = trimmedUser {
                guard isValidUsername(user) else {
                    throw ConfigBackupError.invalidHosts("Invalid SSH user \(user)")
                }
                host.user = user
            } else if let fallbackUser {
                host.user = fallbackUser
            } else {
                throw ConfigBackupError.invalidHosts(
                    "SSH user is required for cross-platform export"
                )
            }

            switch host.authFlavor {
            case .password:
                // Android's HostValidator requires `passwordSaved == true` on PASSWORD hosts.
                host.passwordSaved = true
                host.keyId = nil
            case .sshKey:
                host.passwordSaved = false
                let trimmedKey = host.keyId?.trimmingCharacters(in: .whitespacesAndNewlines)
                    .nilIfEmpty
                if trimmedKey == SavedHost.reservedDeviceKeyId {
                    throw ConfigBackupError.invalidHosts("keyId cannot be reserved 'device'")
                }
                host.keyId = trimmedKey
            case .tailscaleSsh:
                host.passwordSaved = false
                host.keyId = nil
            }

            if let bar = host.barColor?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty {
                guard isValidHexColor(bar) else {
                    throw ConfigBackupError.invalidHosts("Invalid barColor \(bar)")
                }
                host.barColor = bar.uppercased()
            } else {
                host.barColor = nil
            }

            canonical.append(host)
        }

        canonical = try validateDecodedHosts(canonical)
        // Match Android's `sortedHosts` ordering.
        canonical.sort { lhs, rhs in
            if lhs.favorite != rhs.favorite { return lhs.favorite && !rhs.favorite }
            let lName = lhs.displayName.lowercased()
            let rName = rhs.displayName.lowercased()
            if lName != rName { return lName < rName }
            let lAddr = lhs.address.lowercased()
            let rAddr = rhs.address.lowercased()
            if lAddr != rAddr { return lAddr < rAddr }
            if lhs.port != rhs.port { return lhs.port < rhs.port }
            let lUser = lhs.user ?? ""
            let rUser = rhs.user ?? ""
            if lUser != rUser { return lUser < rUser }
            return lhs.id < rhs.id
        }
        return canonical
    }

    private static func validateDecodedHosts(_ hosts: [SavedHost]) throws -> [SavedHost] {
        guard hosts.count <= JsonStorageLimits.maxHostsCount else {
            throw ConfigBackupError.invalidHosts("Too many hosts")
        }
        var seenIds = Set<String>()
        var seenKeys = Set<HostConnectionKey>()
        var result: [SavedHost] = []

        for host in hosts {
            let trimmedId = host.id.trimmingCharacters(in: .whitespacesAndNewlines)
            let trimmedAddress = host.address.trimmingCharacters(in: .whitespacesAndNewlines)
            let trimmedName = host.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmedId.isEmpty,
                trimmedId.count <= ConfigBackupConstants.maxIdLength,
                isDisplaySafe(trimmedId),
                !trimmedId.contains(where: \.isWhitespace)
            else {
                throw ConfigBackupError.invalidHosts("Host id is invalid")
            }
            guard !trimmedName.isEmpty,
                trimmedName.count <= ConfigBackupConstants.maxDisplayNameLength,
                isDisplaySafe(trimmedName)
            else {
                throw ConfigBackupError.invalidHosts("Host displayName is invalid")
            }
            guard !trimmedAddress.isEmpty,
                trimmedAddress.count <= ConfigBackupConstants.maxAddressLength
            else {
                throw ConfigBackupError.invalidHosts("Host address is invalid")
            }
            guard host.port >= 1 else {
                throw ConfigBackupError.invalidHosts("Host port must be in 1..65535")
            }
            if let user = host.user?.trimmingCharacters(in: .whitespacesAndNewlines).nilIfEmpty,
                !isValidUsername(user)
            {
                throw ConfigBackupError.invalidHosts("Host user is invalid")
            }
            if let rawKeyId = host.keyId?.trimmingCharacters(in: .whitespacesAndNewlines),
                rawKeyId == SavedHost.reservedDeviceKeyId
            {
                throw ConfigBackupError.invalidHosts("keyId cannot be reserved 'device'")
            }
            if let bar = host.barColor {
                guard isValidHexColor(bar) else {
                    throw ConfigBackupError.invalidHosts("Invalid barColor \(bar)")
                }
            }
            guard seenIds.insert(host.id).inserted else {
                throw ConfigBackupError.invalidHosts("Duplicate host id \(host.id)")
            }
            let key = connectionKey(for: host)
            guard seenKeys.insert(key).inserted else {
                throw ConfigBackupError.invalidHosts("Duplicate host connection target")
            }
            var normalized = host
            if let bar = normalized.barColor {
                normalized.barColor = bar.uppercased()
            }
            result.append(normalized)
        }
        return result
    }

    private static func normalizeAddressForExport(_ raw: String) throws -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.count <= ConfigBackupConstants.maxAddressLength else {
            throw ConfigBackupError.invalidHosts("Host address is empty or too long")
        }
        guard !trimmed.contains("://"),
            !trimmed.contains(where: {
                $0.isWhitespace || "@/?\\#%".contains($0) || !isDisplaySafe(String($0))
            })
        else {
            throw ConfigBackupError.invalidHosts("Host address contains invalid URI characters")
        }

        let unbracketed: String
        if trimmed.hasPrefix("[") {
            guard trimmed.hasSuffix("]"),
                trimmed.filter({ $0 == "[" }).count == 1,
                trimmed.filter({ $0 == "]" }).count == 1
            else {
                throw ConfigBackupError.invalidHosts("Invalid bracketed IPv6 address")
            }
            unbracketed = String(trimmed.dropFirst().dropLast())
        } else {
            guard !trimmed.contains("["), !trimmed.contains("]") else {
                throw ConfigBackupError.invalidHosts("Invalid host address brackets")
            }
            unbracketed = trimmed
        }

        if unbracketed.contains(":") {
            // Strip optional zone ID and lowercase IPv6 literal.
            let withoutZone = unbracketed.split(separator: "%", maxSplits: 1).first.map(String.init)
                ?? unbracketed
            guard !withoutZone.isEmpty else {
                throw ConfigBackupError.invalidHosts("Invalid IPv6 address")
            }
            return withoutZone.lowercased()
        }

        let withoutDot = unbracketed.hasSuffix(".") ? String(unbracketed.dropLast()) : unbracketed
        guard !withoutDot.isEmpty else {
            throw ConfigBackupError.invalidHosts("Host address is empty")
        }

        if withoutDot.allSatisfy({ $0.isASCII && ($0.isNumber || $0 == ".") }) {
            let parts = withoutDot.split(separator: ".", omittingEmptySubsequences: false)
            guard parts.count == 4 else {
                throw ConfigBackupError.invalidHosts("Invalid IPv4 address")
            }
            var octets: [String] = []
            for part in parts {
                guard !part.isEmpty, let value = Int(part), (0...255).contains(value) else {
                    throw ConfigBackupError.invalidHosts("Invalid IPv4 address")
                }
                octets.append(String(value))
            }
            return octets.joined(separator: ".")
        }

        let labels = withoutDot.split(separator: ".", omittingEmptySubsequences: false)
        for label in labels {
            guard !label.isEmpty, label.count <= 63,
                let first = label.first, let last = label.last,
                first.isASCII && (first.isLetter || first.isNumber),
                last.isASCII && (last.isLetter || last.isNumber),
                label.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") })
            else {
                throw ConfigBackupError.invalidHosts("Invalid hostname label")
            }
        }
        return withoutDot.lowercased()
    }

    private static func clampAndroidTileRect(
        x: Double,
        y: Double,
        width: Double,
        height: Double
    ) -> BackupTileRect {
        let cx = x.isFinite ? min(max(x, -1_000_000), 1_000_000) : 140
        let cy = y.isFinite ? min(max(y, -1_000_000), 1_000_000) : 140
        let cw = width.isFinite ? min(max(width, 160), 100_000) : 920
        let ch = height.isFinite ? min(max(height, 120), 100_000) : 600
        return BackupTileRect(x: cx, y: cy, width: cw, height: ch)
    }

    private static func rememberedSafeName(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
            !trimmed.isEmpty,
            trimmed.count <= ConfigBackupConstants.maxSavedNameLength,
            isDisplaySafe(trimmed)
        else { return nil }
        return trimmed
    }

    private static func isValidUsername(_ user: String) -> Bool {
        guard !user.isEmpty, user.count <= ConfigBackupConstants.maxUserLength else { return false }
        return user.unicodeScalars.allSatisfy { scalar in
            let v = scalar.value
            return (0x30...0x39).contains(v)
                || (0x41...0x5A).contains(v)
                || (0x61...0x7A).contains(v)
                || v == 0x2E || v == 0x5F || v == 0x2B || v == 0x2D
        }
    }

    private static func isDisplaySafe(_ text: String) -> Bool {
        for scalar in text.unicodeScalars {
            let cat = scalar.properties.generalCategory
            switch cat {
            case .control, .format, .surrogate, .privateUse, .unassigned,
                .lineSeparator, .paragraphSeparator:
                return false
            default:
                break
            }
        }
        return true
    }

    private static func extractWindows(
        from doc: ConfigBackupDocument,
        originalHosts: [SavedHost]
    ) -> [SavedOpenWindow] {
        if let macWindows = doc.workspace.macosWindows, !macWindows.isEmpty {
            return macWindows.map { sanitizeWindowGeometry($0) }
        }
        let hostsById = Dictionary(uniqueKeysWithValues: originalHosts.map { ($0.id, $0) })
        var converted: [SavedOpenWindow] = []
        for tile in doc.workspace.tiles {
            guard let host = hostsById[tile.hostId],
                tile.hostFingerprint == host.connectionFingerprint(),
                let windowId = tile.windowId
            else { continue }
            converted.append(
                sanitizeWindowGeometry(
                    SavedOpenWindow(
                        id: tile.id,
                        hostId: tile.hostId,
                        socketName: host.socketName,
                        sessionId: "$\(tile.sessionId)",
                        sessionName: tile.sessionName ?? "$\(tile.sessionId)",
                        windowId: windowId,
                        windowName: tile.windowName ?? "@\(windowId)",
                        serverPid: tile.identity.serverPid,
                        serverStarted: tile.identity.serverStarted,
                        sessionCreated: tile.identity.sessionCreated,
                        frameX: tile.bounds?.x ?? 140,
                        frameY: tile.bounds?.y ?? 140,
                        frameWidth: tile.bounds?.width ?? 920,
                        frameHeight: tile.bounds?.height ?? 600,
                        fontSizePoints: 13.0
                    )
                )
            )
        }
        return converted
    }

    private static func sanitizeWindowGeometry(_ window: SavedOpenWindow) -> SavedOpenWindow {
        var copy = window
        copy.frameX = copy.frameX.isFinite ? copy.frameX : 140
        copy.frameY = copy.frameY.isFinite ? copy.frameY : 140
        copy.frameWidth = copy.frameWidth.isFinite ? min(max(copy.frameWidth, 320), 8192) : 920
        copy.frameHeight = copy.frameHeight.isFinite ? min(max(copy.frameHeight, 220), 8192) : 600
        copy.fontSizePoints =
            copy.fontSizePoints.isFinite ? min(max(copy.fontSizePoints, 8.0), 48.0) : 13.0
        return copy
    }

    private static func connectionKey(for host: SavedHost) -> HostConnectionKey {
        HostConnectionKey(
            addressLower: host.address.lowercased(),
            port: host.port,
            user: host.user
        )
    }

    private static func parseNumericSessionId(_ sessionId: String) -> UInt64? {
        if sessionId.hasPrefix("$") {
            return UInt64(sessionId.dropFirst())
        }
        return UInt64(sessionId)
    }

    private static func isValidHexColor(_ text: String) -> Bool {
        guard text.count == 7, text.first == "#" else { return false }
        return text.dropFirst().allSatisfy { ch in
            ("0"..."9").contains(ch) || ("A"..."F").contains(ch) || ("a"..."f").contains(ch)
        }
    }
}

private extension String {
    var nilIfEmpty: String? {
        isEmpty ? nil : self
    }
}
