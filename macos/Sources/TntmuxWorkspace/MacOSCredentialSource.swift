import Foundation
import TntmuxFFI
import TntmuxModel

/// Non-blocking UniFFI [`CredentialSource`] backed by [`SecretVault`] plus a transient in-memory
/// password cache for interactive macOS password prompts.
///
/// Never blocks on UI or calls back into `TntmuxCore`: when a password host has no saved or cached
/// password, `password(passwordId:)` returns `nil` promptly so `TntmuxCore` returns
/// `TntmuxError.Auth` and Swift UI displays an async password sheet before retrying.
public final class MacOSCredentialSource: CredentialSource, @unchecked Sendable {
    public let vault: SecretVault
    private let lock = NSLock()
    private var ephemeralPasswords: [String: String] = [:]

    public init(vault: SecretVault) {
        self.vault = vault
    }

    /// Stores a session-only password in memory (not written to Keychain) for the next connect.
    public func cacheEphemeralPassword(_ password: String, forHostId hostId: String) {
        guard !hostId.isEmpty else { return }
        lock.withLock { ephemeralPasswords[hostId] = password }
    }

    /// Removes any session-only cached password for `hostId`.
    public func clearEphemeralPassword(forHostId hostId: String) {
        lock.withLock { _ = ephemeralPasswords.removeValue(forKey: hostId) }
    }

    /// Removes every session-only cached password (for example on sleep or shutdown).
    public func clearAllEphemeralPasswords() {
        lock.withLock { ephemeralPasswords.removeAll() }
    }

    /// Generates and stores TNTmux's device Ed25519 key (`keyId == "device"`) if not already stored,
    /// returning its OpenSSH public key line.
    @discardableResult
    public func ensureDeviceKey(comment: String = "tntmux-macos") throws -> String {
        if let existing = try vault.loadPublicKey(keyId: SavedHost.reservedDeviceKeyId),
            try vault.loadPrivateKey(keyId: SavedHost.reservedDeviceKeyId) != nil
        {
            return existing
        }
        let generated = try generateEd25519Key(comment: comment)
        try vault.saveKey(
            keyId: SavedHost.reservedDeviceKeyId,
            publicKeyLine: generated.publicKey,
            privateKeyOpenSSH: generated.privateKey
        )
        return generated.publicKey
    }

    /// Parses and imports an OpenSSH/PEM/PuTTY private key into [`vault`] under `keyId`.
    @discardableResult
    public func importPrivateKey(
        keyId: String,
        pemOrOpenSSHText: String,
        passphrase: String? = nil
    ) throws -> ImportedKey {
        guard !keyId.isEmpty, keyId != SavedHost.reservedDeviceKeyId else {
            throw SecretVaultError.invalidIdentifier
        }
        let parsed = try parsePrivateKey(text: pemOrOpenSSHText, passphrase: passphrase)
        try vault.saveKey(
            keyId: keyId,
            publicKeyLine: parsed.publicKey,
            privateKeyOpenSSH: parsed.privateKey
        )
        return parsed
    }

    // MARK: - UniFFI `CredentialSource`

    public func password(passwordId: String) throws -> String? {
        if let cached = lock.withLock({ ephemeralPasswords[passwordId] }) {
            return cached
        }
        do {
            return try vault.loadPassword(hostId: passwordId)
        } catch SecretVaultError.invalidUtf8 {
            throw CredentialFailure.Lost
        } catch {
            throw CredentialFailure.Busy
        }
    }

    public func key(keyId: String) throws -> SavedKey? {
        do {
            guard let pubLine = try vault.loadPublicKey(keyId: keyId) else {
                return nil
            }
            return SavedKey(publicKey: pubLine, holding: .sealed)
        } catch SecretVaultError.invalidUtf8 {
            throw CredentialFailure.Lost
        } catch {
            throw CredentialFailure.Busy
        }
    }

    public func sign(keyId: String, algorithm: String, data: Data) throws -> Data {
        // macOS Keychain stores keys as `.sealed` OpenSSH material unsealed via `unseal(keyId:)`.
        throw CredentialFailure.Lost
    }

    public func unseal(keyId: String) throws -> Data {
        do {
            guard let privateBytes = try vault.loadPrivateKey(keyId: keyId), !privateBytes.isEmpty
            else {
                throw CredentialFailure.Lost
            }
            return privateBytes
        } catch let failure as CredentialFailure {
            throw failure
        } catch {
            throw CredentialFailure.Busy
        }
    }
}
