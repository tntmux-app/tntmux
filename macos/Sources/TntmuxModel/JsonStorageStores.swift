import CoreGraphics
import Foundation

/// Atomic JSON persistence for saved hosts (`hosts.json`), open standalone windows
/// (`windows.json`), and user preferences (`preferences.json`).
public enum JsonStorageLimits {
    public static let maxHostsCount = 4096
    public static let maxHostsFileBytes = 1024 * 1024
    public static let maxWindowsCount = 256
    public static let maxWindowsFileBytes = 512 * 1024
    public static let maxPreferencesFileBytes = 256 * 1024
}

/// On-disk envelope matching Android's schema-1 `HostCatalog`.
public struct HostCatalogDocument: Sendable, Equatable, Codable {
    public var schema: Int
    public var hosts: [SavedHost]

    public init(schema: Int = 1, hosts: [SavedHost] = []) {
        self.schema = schema
        self.hosts = hosts
    }
}

/// On-disk envelope for persisted standalone macOS windows (`windows.json`).
public struct OpenWindowsDocument: Sendable, Equatable, Codable {
    public var schema: Int
    public var windows: [SavedOpenWindow]

    public init(schema: Int = 1, windows: [SavedOpenWindow] = []) {
        self.schema = schema
        self.windows = windows
    }
}

/// Durable atomic JSON store for [`SavedHost`] records.
public struct HostCatalogStore: Sendable {
    public let fileURL: URL

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public func load() throws -> [SavedHost] {
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return [] }
        let data = try Data(contentsOf: fileURL)
        guard data.count <= JsonStorageLimits.maxHostsFileBytes else {
            throw CocoaError(.fileReadTooLarge)
        }
        let doc = try JSONDecoder().decode(HostCatalogDocument.self, from: data)
        guard doc.schema == 1 else {
            throw CocoaError(.coderReadCorrupt)
        }
        return Self.deduplicate(doc.hosts)
    }

    public func save(_ hosts: [SavedHost]) throws {
        let cleaned = Array(Self.deduplicate(hosts).prefix(JsonStorageLimits.maxHostsCount))
        let doc = HostCatalogDocument(schema: 1, hosts: cleaned)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(doc)
        guard data.count <= JsonStorageLimits.maxHostsFileBytes else {
            throw CocoaError(.fileWriteOutOfSpace)
        }
        try FileManager.default.createDirectory(
            at: fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try data.write(to: fileURL, options: .atomic)
    }

    private static func deduplicate(_ hosts: [SavedHost]) -> [SavedHost] {
        var seenIds = Set<String>()
        var result: [SavedHost] = []
        result.reserveCapacity(hosts.count)
        for host in hosts where !host.id.isEmpty && seenIds.insert(host.id).inserted {
            result.append(host)
        }
        return result
    }
}

/// Durable atomic JSON store for persisted standalone macOS windows (`windows.json`).
public struct OpenWindowStore: Sendable {
    public let fileURL: URL

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public func load() throws -> [SavedOpenWindow] {
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return [] }
        let data = try Data(contentsOf: fileURL)
        guard data.count <= JsonStorageLimits.maxWindowsFileBytes else {
            throw CocoaError(.fileReadTooLarge)
        }
        let doc = try JSONDecoder().decode(OpenWindowsDocument.self, from: data)
        guard doc.schema == 1 else {
            throw CocoaError(.coderReadCorrupt)
        }
        var seen = Set<String>()
        return doc.windows.filter { !$0.id.isEmpty && seen.insert($0.id).inserted }
    }

    public func save(_ windows: [SavedOpenWindow]) throws {
        var seen = Set<String>()
        let unique = windows.filter { !$0.id.isEmpty && seen.insert($0.id).inserted }
        let doc = OpenWindowsDocument(
            schema: 1,
            windows: Array(unique.prefix(JsonStorageLimits.maxWindowsCount))
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(doc)
        guard data.count <= JsonStorageLimits.maxWindowsFileBytes else {
            throw CocoaError(.fileWriteOutOfSpace)
        }
        try FileManager.default.createDirectory(
            at: fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try data.write(to: fileURL, options: .atomic)
    }
}

/// Durable atomic JSON store for [`AppPreferences`].
public struct PreferencesStore: Sendable {
    public let fileURL: URL

    public init(fileURL: URL) {
        self.fileURL = fileURL
    }

    public func load() throws -> AppPreferences {
        guard FileManager.default.fileExists(atPath: fileURL.path) else {
            return AppPreferences()
        }
        let data = try Data(contentsOf: fileURL)
        guard data.count <= JsonStorageLimits.maxPreferencesFileBytes else {
            throw CocoaError(.fileReadTooLarge)
        }
        return try JSONDecoder().decode(AppPreferences.self, from: data)
    }

    public func save(_ preferences: AppPreferences) throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        let data = try encoder.encode(preferences)
        guard data.count <= JsonStorageLimits.maxPreferencesFileBytes else {
            throw CocoaError(.fileWriteOutOfSpace)
        }
        try FileManager.default.createDirectory(
            at: fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try data.write(to: fileURL, options: .atomic)
    }
}

/// Clamps restored window frames into active display visible bounds so windows saved on a
/// disconnected external monitor never restore off-screen.
public enum ScreenFrameClamping {
    public static let minWidth: CGFloat = 320
    public static let minHeight: CGFloat = 220

    public static func clamp(
        _ frame: CGRect,
        screens: [CGRect],
        fallback: CGRect = CGRect(x: 140, y: 140, width: 920, height: 600)
    ) -> CGRect {
        guard !screens.isEmpty else { return fallback }
        guard frame.origin.x.isFinite, frame.origin.y.isFinite,
            frame.size.width.isFinite, frame.size.height.isFinite
        else {
            return fallback
        }

        // Pick the screen with the largest intersection area, falling back to the primary screen.
        let targetScreen =
            screens.max { lhs, rhs in
                let a = lhs.intersection(frame)
                let b = rhs.intersection(frame)
                let areaA = a.isNull ? 0 : a.width * a.height
                let areaB = b.isNull ? 0 : b.width * b.height
                return areaA < areaB
            } ?? screens[0]

        let maxW = max(minWidth, targetScreen.width)
        let maxH = max(minHeight, targetScreen.height)
        let width = min(max(frame.width, minWidth), maxW)
        let height = min(max(frame.height, minHeight), maxH)

        let minX = targetScreen.minX
        let maxX = max(minX, targetScreen.maxX - width)
        let minY = targetScreen.minY
        let maxY = max(minY, targetScreen.maxY - height)

        let x = min(max(frame.origin.x, minX), maxX)
        let y = min(max(frame.origin.y, minY), maxY)
        return CGRect(x: x, y: y, width: width, height: height)
    }
}
