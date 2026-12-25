//! Generates keys and translates imported key material for the app.

use tntmux_core::{keys, ssh_key};

use crate::{InvalidArgumentReason, RetryClass, TntmuxError};

/// A new Ed25519 key, made where the Keystore can't hold one. Its private half
/// is for the app to encrypt at once; `GeneratedKey` has no `Debug`.
#[derive(uniffi::Record)]
pub struct GeneratedKey {
    /// OpenSSH-encoded and unencrypted.
    pub private_key: Vec<u8>,
    /// The OpenSSH public-key line.
    pub public_key: String,
}

/// Generates an Ed25519 key with `comment`, for a device whose Keystore can't hold one. Fails
/// with `InvalidArgument` (`InvalidPublicKey`) if the key can't be made or encoded.
#[uniffi::export]
pub fn generate_ed25519_key(comment: String) -> Result<GeneratedKey, TntmuxError> {
    let key = keys::generate_ed25519(&comment).map_err(key_error)?;
    Ok(GeneratedKey {
        private_key: key
            .to_openssh(ssh_key::LineEnding::LF)
            .map_err(key_error)?
            .as_bytes()
            .to_vec(),
        public_key: key.public_key().to_openssh().map_err(key_error)?,
    })
}

/// Returns the OpenSSH public-key line of an Ed25519 key the Keystore holds, from the raw 32
/// bytes of its public half, so the app can show and copy it. Fails with `InvalidArgument`
/// (`InvalidPublicKey`) when `raw` isn't 32 bytes.
#[uniffi::export]
pub fn ed25519_public_key_line(raw: Vec<u8>, comment: String) -> Result<String, TntmuxError> {
    keys::ed25519_public_key(&raw, &comment)
        .and_then(|key| key.to_openssh())
        .map_err(key_error)
}

/// A private key read for import. The app puts it in the Keystore from
/// [`ImportedKeyMaterial`] where the Keystore holds its type, and otherwise
/// encrypts [`ImportedKey::private_key`]; it has no `Debug`.
#[derive(uniffi::Record)]
pub struct ImportedKey {
    /// The SSH algorithm: `ssh-ed25519`, `ecdsa-sha2-nistp256` (`-nistp384`,
    /// `-nistp521`) or `ssh-rsa`.
    pub algorithm: String,
    /// The key size in bits: 256 for Ed25519, the curve's for ECDSA, the
    /// modulus's for RSA.
    pub bits: u32,
    /// The OpenSSH public-key line, with the key's own comment.
    pub public_key: String,
    /// The SHA-256 fingerprint (`SHA256:…`).
    pub fingerprint: String,
    /// OpenSSH-encoded and unencrypted.
    pub private_key: Vec<u8>,
    /// The key material to import into the platform's key store.
    pub material: ImportedKeyMaterial,
}

/// A private key's numbers, big-endian and unsigned, as Android's key
/// factories take them.
#[derive(uniffi::Enum)]
pub enum ImportedKeyMaterial {
    /// An Ed25519 key's 32-byte seed.
    Ed25519 {
        /// The 32-byte Ed25519 seed.
        seed: Vec<u8>,
    },
    /// An ECDSA key's curve and private scalar.
    Ecdsa {
        /// The curve's standard name: `secp256r1`, `secp384r1` or `secp521r1`.
        curve: String,
        /// The private scalar on the named curve.
        scalar: Vec<u8>,
    },
    /// The CRT exponents follow from these.
    Rsa {
        /// The modulus, p × q.
        modulus: Vec<u8>,
        /// The public exponent, e.
        public_exponent: Vec<u8>,
        /// The private exponent, d.
        private_exponent: Vec<u8>,
        /// The first prime factor of the modulus, p.
        prime_p: Vec<u8>,
        /// The second prime factor of the modulus, q.
        prime_q: Vec<u8>,
        /// q⁻¹ mod p.
        crt_coefficient: Vec<u8>,
    },
}

/// Why [`parse_private_key`] can't import a private key.
#[derive(Debug, uniffi::Error)]
pub enum KeyImportError {
    /// Not a private key in a format the core reads: OpenSSH, PEM (PKCS#1, PKCS#8, or SEC1),
    /// or PuTTY.
    NotAKey,
    /// Encrypted, and no passphrase was given.
    PassphraseNeeded,
    /// The passphrase doesn't open it.
    WrongPassphrase,
    /// Encrypted in a way the core can't open, or with a key derivation too costly to run on a
    /// phone.
    UnsupportedEncryption,
    /// A DSA key, which current OpenSSH refuses.
    Dsa,
    /// A security-key (FIDO) key, whose private half never leaves its device.
    SecurityKey,
    /// RSA of a size the Keystore can't hold: it takes 2048, 3072, or 4096 bits.
    RsaSize {
        /// The supplied modulus size in bits.
        bits: u32,
    },
    /// Any other key type.
    Unsupported {
        /// The unsupported key's algorithm name.
        algorithm: String,
    },
}

impl std::fmt::Display for KeyImportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl From<keys::ImportRefusal> for KeyImportError {
    fn from(value: keys::ImportRefusal) -> Self {
        use keys::ImportRefusal as Refusal;
        match value {
            Refusal::NotAKey => Self::NotAKey,
            Refusal::PassphraseNeeded => Self::PassphraseNeeded,
            Refusal::WrongPassphrase => Self::WrongPassphrase,
            Refusal::UnsupportedEncryption => Self::UnsupportedEncryption,
            Refusal::Dsa => Self::Dsa,
            Refusal::SecurityKey => Self::SecurityKey,
            Refusal::RsaSize { bits } => Self::RsaSize { bits },
            Refusal::Unsupported { algorithm } => Self::Unsupported { algorithm },
        }
    }
}

/// Reads the private key in `text` for import, decrypting it with `passphrase` where it's
/// encrypted.
///
/// It reads OpenSSH, PEM, and PuTTY files, and imports Ed25519, ECDSA (P-256, P-384, or P-521),
/// and RSA of 2048, 3072, or 4096 bits. It reads the encryption from the file's headers first,
/// so it refuses encryption it can't open, or whose key derivation would cost too much on a
/// phone, before it derives anything. Each refusal is a typed [`KeyImportError`].
#[uniffi::export]
pub fn parse_private_key(
    text: String,
    passphrase: Option<String>,
) -> Result<ImportedKey, KeyImportError> {
    let key = keys::parse_private_key(&text, passphrase.as_deref())?;
    imported_key(&key).ok_or(KeyImportError::NotAKey)
}

fn imported_key(key: &ssh_key::PrivateKey) -> Option<ImportedKey> {
    use ssh_key::private::{EcdsaKeypair, KeypairData};
    let bytes = |value: &ssh_key::Mpint| value.as_bytes().to_vec();
    let (bits, material) = match key.key_data() {
        KeypairData::Ed25519(pair) => (
            256,
            ImportedKeyMaterial::Ed25519 {
                seed: pair.private.to_bytes().to_vec(),
            },
        ),
        KeypairData::Ecdsa(pair) => {
            let (curve, bits, scalar) = match pair {
                EcdsaKeypair::NistP256 { private, .. } => {
                    ("secp256r1", 256, private.as_slice().to_vec())
                }
                EcdsaKeypair::NistP384 { private, .. } => {
                    ("secp384r1", 384, private.as_slice().to_vec())
                }
                EcdsaKeypair::NistP521 { private, .. } => {
                    ("secp521r1", 521, private.as_slice().to_vec())
                }
            };
            (
                bits,
                ImportedKeyMaterial::Ecdsa {
                    curve: curve.into(),
                    scalar,
                },
            )
        }
        KeypairData::Rsa(pair) => (
            keys::rsa_bits(key.public_key()),
            ImportedKeyMaterial::Rsa {
                modulus: bytes(pair.public().n()),
                public_exponent: bytes(pair.public().e()),
                private_exponent: bytes(pair.private().d()),
                prime_p: bytes(pair.private().p()),
                prime_q: bytes(pair.private().q()),
                crt_coefficient: bytes(pair.private().iqmp()),
            },
        ),
        _ => return None,
    };
    Some(ImportedKey {
        algorithm: key.algorithm().as_str().into(),
        bits,
        public_key: key.public_key().to_openssh().ok()?,
        fingerprint: key.fingerprint(ssh_key::HashAlg::Sha256).to_string(),
        private_key: key
            .to_openssh(ssh_key::LineEnding::LF)
            .ok()?
            .as_bytes()
            .to_vec(),
        material,
    })
}

/// Returns the SHA-256 fingerprint (`SHA256:…`) of an OpenSSH public-key line. Fails with
/// `InvalidArgument` (`InvalidPublicKey`) when the line doesn't parse.
#[uniffi::export]
pub fn public_key_fingerprint(public_key: String) -> Result<String, TntmuxError> {
    let key = ssh_key::PublicKey::from_openssh(&public_key).map_err(key_error)?;
    Ok(key.fingerprint(ssh_key::HashAlg::Sha256).to_string())
}

fn key_error(_: ssh_key::Error) -> TntmuxError {
    TntmuxError::InvalidArgument {
        reason: InvalidArgumentReason::InvalidPublicKey,
        retry: RetryClass::Fatal,
    }
}
