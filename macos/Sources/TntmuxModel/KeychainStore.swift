import Foundation
import Security

/// Typed errors raised by [`SecretVault`] implementations.
public enum SecretVaultError: Error, Sendable, Equatable {
    case keychainStatus(OSStatus)
    case invalidUtf8
    case invalidIdentifier
}

/// Persistent secret storage abstraction for SSH passwords and imported/device SSH keys.
///
/// Production code uses [`MacOSKeychainStore`] scoped to [`BundleFlavor.keychainService`] with
/// `ThisDeviceOnly` accessibility; unit tests use [`InMemorySecretVault`].
public protocol SecretVault: Sendable {
    func savePassword(_ password: String, hostId: String) throws
    func loadPassword(hostId: String) throws -> String?
    func deletePassword(hostId: String) throws

    func saveKey(keyId: String, publicKeyLine: String, privateKeyOpenSSH: Data) throws
    func loadPublicKey(keyId: String) throws -> String?
    func loadPrivateKey(keyId: String) throws -> Data?
    func deleteKey(keyId: String) throws
    func listKeyIds() throws -> [String]
}

/// macOS Keychain secret store isolated per [`BundleFlavor`] (`com.tntmux` vs `com.tntmux.dev`).
///
/// Uses `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` so SSH keys and host passwords never
/// sync to iCloud Keychain or collide across release and development bundles.
public final class MacOSKeychainStore: SecretVault, Sendable {
    public let service: String

    private static let passwordPrefix = "password:"
    private static let publicKeyPrefix = "sshkey-pub:"
    private static let privateKeyPrefix = "sshkey-priv:"

    public init(service: String) {
        self.service = service
    }

    public convenience init(flavor: BundleFlavor) {
        self.init(service: flavor.keychainService)
    }

    public func savePassword(_ password: String, hostId: String) throws {
        guard !hostId.isEmpty else { throw SecretVaultError.invalidIdentifier }
        try upsertGenericPassword(
            account: Self.passwordPrefix + hostId,
            data: Data(password.utf8)
        )
    }

    public func loadPassword(hostId: String) throws -> String? {
        guard !hostId.isEmpty else { return nil }
        guard let data = try readGenericPassword(account: Self.passwordPrefix + hostId) else {
            return nil
        }
        guard let value = String(data: data, encoding: .utf8) else {
            throw SecretVaultError.invalidUtf8
        }
        return value
    }

    public func deletePassword(hostId: String) throws {
        guard !hostId.isEmpty else { return }
        try deleteGenericPassword(account: Self.passwordPrefix + hostId)
    }

    public func saveKey(keyId: String, publicKeyLine: String, privateKeyOpenSSH: Data) throws {
        guard !keyId.isEmpty else { throw SecretVaultError.invalidIdentifier }
        try upsertGenericPassword(
            account: Self.publicKeyPrefix + keyId,
            data: Data(publicKeyLine.utf8)
        )
        try upsertGenericPassword(
            account: Self.privateKeyPrefix + keyId,
            data: privateKeyOpenSSH
        )
    }

    public func loadPublicKey(keyId: String) throws -> String? {
        guard !keyId.isEmpty else { return nil }
        guard let data = try readGenericPassword(account: Self.publicKeyPrefix + keyId) else {
            return nil
        }
        guard let value = String(data: data, encoding: .utf8) else {
            throw SecretVaultError.invalidUtf8
        }
        return value
    }

    public func loadPrivateKey(keyId: String) throws -> Data? {
        guard !keyId.isEmpty else { return nil }
        return try readGenericPassword(account: Self.privateKeyPrefix + keyId)
    }

    public func deleteKey(keyId: String) throws {
        guard !keyId.isEmpty else { return }
        try deleteGenericPassword(account: Self.publicKeyPrefix + keyId)
        try deleteGenericPassword(account: Self.privateKeyPrefix + keyId)
    }

    public func listKeyIds() throws -> [String] {
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecReturnAttributes: true,
            kSecMatchLimit: kSecMatchLimitAll,
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return []
        }
        guard status == errSecSuccess else {
            throw SecretVaultError.keychainStatus(status)
        }
        guard let items = result as? [[String: Any]] else {
            return []
        }
        var ids: [String] = []
        for item in items {
            if let account = item[kSecAttrAccount as String] as? String,
                account.hasPrefix(Self.publicKeyPrefix)
            {
                ids.append(String(account.dropFirst(Self.publicKeyPrefix.count)))
            }
        }
        return ids.sorted()
    }

    private func upsertGenericPassword(account: String, data: Data) throws {
        let baseQuery: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
        ]
        let attributes: [CFString: Any] = [
            kSecValueData: data,
            kSecAttrAccessible: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]

        let updateStatus = SecItemUpdate(baseQuery as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess {
            return
        }
        if updateStatus != errSecItemNotFound {
            throw SecretVaultError.keychainStatus(updateStatus)
        }

        var addQuery = baseQuery
        addQuery[kSecValueData] = data
        addQuery[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
        guard addStatus == errSecSuccess else {
            throw SecretVaultError.keychainStatus(addStatus)
        }
    }

    private func readGenericPassword(account: String) throws -> Data? {
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
            kSecReturnData: true,
            kSecMatchLimit: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return nil
        }
        guard status == errSecSuccess else {
            throw SecretVaultError.keychainStatus(status)
        }
        return result as? Data
    }

    private func deleteGenericPassword(account: String) throws {
        let query: [CFString: Any] = [
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecAttrAccount: account,
        ]
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw SecretVaultError.keychainStatus(status)
        }
    }
}

/// Thread-safe in-memory [`SecretVault`] for headless unit tests.
public final class InMemorySecretVault: SecretVault, @unchecked Sendable {
    private let lock = NSLock()
    private var passwords: [String: String] = [:]
    private var publicKeys: [String: String] = [:]
    private var privateKeys: [String: Data] = [:]

    public init() {}

    public func savePassword(_ password: String, hostId: String) throws {
        guard !hostId.isEmpty else { throw SecretVaultError.invalidIdentifier }
        lock.withLock { passwords[hostId] = password }
    }

    public func loadPassword(hostId: String) throws -> String? {
        lock.withLock { passwords[hostId] }
    }

    public func deletePassword(hostId: String) throws {
        lock.withLock { _ = passwords.removeValue(forKey: hostId) }
    }

    public func saveKey(keyId: String, publicKeyLine: String, privateKeyOpenSSH: Data) throws {
        guard !keyId.isEmpty else { throw SecretVaultError.invalidIdentifier }
        lock.withLock {
            publicKeys[keyId] = publicKeyLine
            privateKeys[keyId] = privateKeyOpenSSH
        }
    }

    public func loadPublicKey(keyId: String) throws -> String? {
        lock.withLock { publicKeys[keyId] }
    }

    public func loadPrivateKey(keyId: String) throws -> Data? {
        lock.withLock { privateKeys[keyId] }
    }

    public func deleteKey(keyId: String) throws {
        lock.withLock {
            _ = publicKeys.removeValue(forKey: keyId)
            _ = privateKeys.removeValue(forKey: keyId)
        }
    }

    public func listKeyIds() throws -> [String] {
        lock.withLock { Array(publicKeys.keys).sorted() }
    }
}
