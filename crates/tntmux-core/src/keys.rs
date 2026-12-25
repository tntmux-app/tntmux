//! The app's SSH keys (`docs/security/host-keys-and-auth.md`,
//! "Authentication chain"): the device key's generation where the
//! platform keystore can't hold an Ed25519 key, and the public half of a key
//! the keystore holds. The app keeps the private halves: in the keystore, or
//! encrypted with a keystore key.

use std::convert::Infallible;

use ssh_key::public::{Ed25519PublicKey, KeyData};
use ssh_key::rand_core::{TryCryptoRng, TryRng};
use ssh_key::{Algorithm, PrivateKey, PublicKey};

/// OS randomness for key generation, wired through ssh-key's re-exported
/// `getrandom` so no new dependency enters the tree.
pub struct OsRng;

impl TryRng for OsRng {
    type Error = Infallible;

    fn try_next_u32(&mut self) -> Result<u32, Self::Error> {
        let mut bytes = [0u8; 4];
        self.try_fill_bytes(&mut bytes)?;
        Ok(u32::from_le_bytes(bytes))
    }

    fn try_next_u64(&mut self) -> Result<u64, Self::Error> {
        let mut bytes = [0u8; 8];
        self.try_fill_bytes(&mut bytes)?;
        Ok(u64::from_le_bytes(bytes))
    }

    fn try_fill_bytes(&mut self, dst: &mut [u8]) -> Result<(), Self::Error> {
        ssh_key::getrandom::fill(dst).expect("OS RNG is unavailable");
        Ok(())
    }
}

impl TryCryptoRng for OsRng {}

/// A new Ed25519 key with `comment`.
pub fn generate_ed25519(comment: &str) -> Result<PrivateKey, ssh_key::Error> {
    let mut key = PrivateKey::random(&mut OsRng, Algorithm::Ed25519)?;
    key.set_comment(comment);
    Ok(key)
}

/// The public key of an Ed25519 key a keystore holds, from the raw 32 bytes
/// the keystore gives.
pub fn ed25519_public_key(raw: &[u8], comment: &str) -> Result<PublicKey, ssh_key::Error> {
    let bytes: [u8; 32] = raw.try_into().map_err(|_| ssh_key::Error::FormatEncoding)?;
    Ok(PublicKey::new(
        KeyData::Ed25519(Ed25519PublicKey(bytes)),
        comment,
    ))
}

/// The largest key file the app reads for an import.
pub const MAX_KEY_FILE_BYTES: usize = 64 * 1024;

/// RSA sizes an import accepts: the ones the Android Keystore holds. An RSA
/// key never signs in-process (RUSTSEC-2023-0071), so one the Keystore can't
/// hold could never sign at all.
pub const IMPORTABLE_RSA_BITS: [u32; 3] = [2048, 3072, 4096];

/// Why a private key can't be imported. Each is one line in the app.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ImportRefusal {
    /// Not a private key in a format read here: OpenSSH, PEM (PKCS#1,
    /// PKCS#8, SEC1) or PuTTY.
    NotAKey,
    /// Encrypted, and no passphrase was given.
    PassphraseNeeded,
    /// The passphrase doesn't open it.
    WrongPassphrase,
    /// Encrypted in a way this build can't open, or with a key derivation
    /// too costly to run on a phone.
    UnsupportedEncryption,
    /// DSA, which current OpenSSH no longer accepts.
    Dsa,
    /// A security-key (FIDO) key: its private half never leaves the device.
    SecurityKey,
    /// RSA of a size the Keystore can't hold.
    RsaSize { bits: u32 },
    /// Any other key type.
    Unsupported { algorithm: String },
}

/// The private key in `text`, decrypted with `passphrase` where it's
/// encrypted, if the app can import it: Ed25519, ECDSA (P-256, P-384, P-521),
/// or RSA of an [`IMPORTABLE_RSA_BITS`] size. Encryption is read from the
/// key's headers first, so encryption this build can't open, or whose key
/// derivation would cost too much, is refused before anything is derived.
#[cfg(feature = "transport-russh")]
pub fn parse_private_key(
    text: &str,
    passphrase: Option<&str>,
) -> Result<PrivateKey, ImportRefusal> {
    if text.len() > MAX_KEY_FILE_BYTES {
        return Err(ImportRefusal::NotAKey);
    }
    let checked = headers::check(text)?;
    // A passphrase makes russh read a plain PKCS#8 or SEC1 key as encrypted.
    let passphrase = passphrase.filter(|passphrase| checked.encrypted && !passphrase.is_empty());
    if checked.encrypted && passphrase.is_none() {
        return Err(ImportRefusal::PassphraseNeeded);
    }
    let key =
        russh::keys::decode_secret_key(&checked.text, passphrase).map_err(|error| match error {
            russh::keys::Error::UnknownAlgorithm(oid) => {
                headers::unknown_algorithm(&oid.to_string())
            }
            _ if checked.encrypted => ImportRefusal::WrongPassphrase,
            _ => ImportRefusal::NotAKey,
        })?;
    importable(&key)?;
    Ok(key)
}

/// Whether `key` is a type and size the app imports. (DSA never gets here:
/// [`parse_private_key`] names it first, and this build can't decode it.)
pub fn importable(key: &PrivateKey) -> Result<(), ImportRefusal> {
    match key.algorithm() {
        Algorithm::Ed25519 | Algorithm::Ecdsa { .. } => Ok(()),
        Algorithm::Rsa { .. } => {
            let bits = rsa_bits(key.public_key());
            if IMPORTABLE_RSA_BITS.contains(&bits) {
                Ok(())
            } else {
                Err(ImportRefusal::RsaSize { bits })
            }
        }
        Algorithm::SkEd25519 | Algorithm::SkEcdsaSha2NistP256 => Err(ImportRefusal::SecurityKey),
        other => Err(ImportRefusal::Unsupported {
            algorithm: other.to_string(),
        }),
    }
}

/// An RSA public key's modulus size in bits; 0 for any other key.
pub fn rsa_bits(key: &PublicKey) -> u32 {
    let KeyData::Rsa(rsa) = key.key_data() else {
        return 0;
    };
    let modulus = rsa.n().as_bytes();
    modulus.first().map_or(0, |first| {
        (modulus.len() as u32) * 8 - first.leading_zeros()
    })
}

/// One DER element with `tag`: its contents, and the bytes after it. Lengths
/// take at most two bytes, which covers every ECDSA signature and every key
/// file an import reads.
#[cfg(feature = "transport-russh")]
pub(crate) fn der_element(bytes: &[u8], tag: u8) -> Option<(&[u8], &[u8])> {
    let (&found, rest) = bytes.split_first()?;
    if found != tag {
        return None;
    }
    let (&length, rest) = rest.split_first()?;
    let (length, rest) = match length {
        0..=0x7f => (usize::from(length), rest),
        0x81 => {
            let (&length, rest) = rest.split_first()?;
            (usize::from(length), rest)
        }
        0x82 => {
            let (length, rest) = rest.split_at_checked(2)?;
            (usize::from(length[0]) << 8 | usize::from(length[1]), rest)
        }
        _ => return None,
    };
    rest.split_at_checked(length)
}

/// A key file's key, checked before anything is derived or decrypted, and
/// the text russh then reads: for PEM, only the block checked, rebuilt, so
/// russh reads exactly what was checked.
#[cfg(feature = "transport-russh")]
mod headers {
    use std::collections::HashMap;

    use super::ImportRefusal::{self, Dsa, NotAKey, UnsupportedEncryption};
    use super::der_element;
    use ssh_key::encoding::base64::{Base64, Encoding as _};

    /// The most key-derivation work an import does before it refuses the key
    /// as [`ImportRefusal::UnsupportedEncryption`]: room for each tool's
    /// settings, and seconds, not hours, on a phone.
    pub(super) const MAX_BCRYPT_ROUNDS: u32 = 1000;
    pub(super) const MAX_PBKDF2_ITERATIONS: u64 = 2_000_000;
    pub(super) const MAX_ARGON2_MEMORY_KIB: u64 = 256 * 1024;
    /// Argon2's memory times its passes.
    pub(super) const MAX_ARGON2_WORK_KIB: u64 = 8 * 1024 * 1024;
    /// Matches ssh-key's PPK v3 pass cap (`1 << 10`), so costly keys refuse before decryption.
    pub(super) const MAX_ARGON2_PASSES: u64 = 1024;
    pub(super) const MAX_ARGON2_LANES: u64 = 16;

    const PBES2: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x05, 0x0d];
    const PBKDF2: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x05, 0x0c];
    /// hmacWithSHA224 to hmacWithSHA512, less their last byte: 8 to 11.
    /// (HMAC-SHA-1, PBKDF2's default, isn't in this build.)
    const HMAC_SHA2: &[u8] = &[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x02];
    /// AES, less its last byte: CBC 2, 22 and 42; GCM 6 and 46.
    const AES: &[u8] = &[0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x01];

    /// The PEM labels russh reads, and DSA's.
    const KEY_LABELS: [&str; 6] = [
        "OPENSSH PRIVATE KEY",
        "RSA PRIVATE KEY",
        "EC PRIVATE KEY",
        "PRIVATE KEY",
        "ENCRYPTED PRIVATE KEY",
        "DSA PRIVATE KEY",
    ];
    const AES_128_CBC: &str = "DEK-Info: AES-128-CBC,";
    /// The headers ssh-key reads in a PuTTY key, besides its two `-Lines`
    /// blocks; it refuses any other.
    const PUTTY_HEADERS: [&str; 8] = [
        "Encryption",
        "Comment",
        "Private-MAC",
        "Key-Derivation",
        "Argon2-Memory",
        "Argon2-Passes",
        "Argon2-Parallelism",
        "Argon2-Salt",
    ];

    pub(super) struct Checked {
        /// What russh reads.
        pub(super) text: String,
        pub(super) encrypted: bool,
    }

    /// The key in `text`, and whether it's encrypted. Refuses DSA, and
    /// encryption this build can't open or whose key derivation costs too
    /// much.
    pub(super) fn check(text: &str) -> Result<Checked, ImportRefusal> {
        // A byte-order mark, and blank lines around the key, don't matter.
        let text = text.trim_start_matches('\u{feff}').trim();
        if text.starts_with("PuTTY-User-Key-File-") {
            return Ok(Checked {
                encrypted: putty(text)?,
                text: text.into(),
            });
        }
        let block = Block::find(text)?;
        let (encrypted, dek_info) = match block.label {
            "OPENSSH PRIVATE KEY" => (openssh(&block.body)?, None),
            "ENCRYPTED PRIVATE KEY" => (pkcs8(&block.body)?, None),
            "DSA PRIVATE KEY" => return Err(Dsa),
            _ => {
                let dek_info = legacy_pem(&block)?;
                (dek_info.is_some(), dek_info)
            }
        };
        Ok(Checked {
            text: block.rebuilt(dek_info),
            encrypted,
        })
    }

    /// The refusal for a PKCS#8 key whose algorithm russh doesn't read.
    pub(super) fn unknown_algorithm(oid: &str) -> ImportRefusal {
        match oid {
            "1.2.840.10040.4.1" => Dsa,
            "1.3.101.113" => ImportRefusal::Unsupported {
                algorithm: "Ed448".into(),
            },
            _ => ImportRefusal::Unsupported {
                algorithm: oid.into(),
            },
        }
    }

    /// A PEM block holding a private key.
    struct Block<'a> {
        label: &'a str,
        headers: Vec<&'a str>,
        body: Vec<u8>,
    }

    impl<'a> Block<'a> {
        /// The first private-key block in `text`; anything before it, such
        /// as a certificate, is skipped. A block with any line that's
        /// neither a header nor base64 (another BEGIN included) isn't a key.
        fn find(text: &'a str) -> Result<Self, ImportRefusal> {
            let mut lines = text.lines().map(str::trim);
            let label = lines
                .find_map(|line| {
                    let label = line.strip_prefix("-----BEGIN ")?.strip_suffix("-----")?;
                    KEY_LABELS.contains(&label).then_some(label)
                })
                .ok_or(NotAKey)?;
            let mut headers = Vec::new();
            let mut body = String::new();
            // As for russh, any END line ends the block, and so does the
            // file's end.
            for line in lines.take_while(|line| !line.starts_with("-----END ")) {
                if line.contains(':') {
                    headers.push(line);
                } else if line
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || b"+/=".contains(&byte))
                {
                    body.push_str(line);
                } else {
                    return Err(NotAKey);
                }
            }
            let body = Base64::decode_vec(&body).map_err(|_| NotAKey)?;
            Ok(Self {
                label,
                headers,
                body,
            })
        }

        /// The block as russh reads it: its label, the `DEK-Info` header
        /// when its encryption is kept, and its body re-encoded.
        fn rebuilt(&self, dek_info: Option<&str>) -> String {
            let label = self.label;
            let dek_info = dek_info
                .map(|header| format!("{header}\n"))
                .unwrap_or_default();
            let body = Base64::encode_string(&self.body);
            format!("-----BEGIN {label}-----\n{dek_info}{body}\n-----END {label}-----\n")
        }
    }

    /// PEM with OpenSSL's `Proc-Type` and `DEK-Info` headers, which russh
    /// opens only for an RSA key with AES-128-CBC: that `DEK-Info` header,
    /// to keep.
    fn legacy_pem<'a>(block: &Block<'a>) -> Result<Option<&'a str>, ImportRefusal> {
        if !block.headers.iter().any(|header| {
            header.starts_with("Proc-Type: 4,ENCRYPTED") || header.starts_with("DEK-Info:")
        }) {
            return Ok(None);
        }
        let Some(dek_info) = block
            .headers
            .iter()
            .find(|header| header.starts_with(AES_128_CBC))
            .filter(|_| block.label == "RSA PRIVATE KEY")
        else {
            return Err(UnsupportedEncryption);
        };
        let iv = &dek_info[AES_128_CBC.len()..];
        if iv.len() != 32
            || !iv.bytes().all(|byte| byte.is_ascii_hexdigit())
            || block.body.is_empty()
            || !block.body.len().is_multiple_of(16)
        {
            return Err(NotAKey);
        }
        Ok(Some(dek_info))
    }

    /// An OpenSSH key, read as russh reads it, which derives nothing.
    fn openssh(body: &[u8]) -> Result<bool, ImportRefusal> {
        let key = match ssh_key::PrivateKey::from_bytes(body) {
            Ok(key) => key,
            Err(ssh_key::Error::Crypto) => {
                return Err(openssh_out_of_range_bcrypt_refusal(body).unwrap_or(NotAKey));
            }
            Err(_) => return Err(NotAKey),
        };
        if key.algorithm() == ssh_key::Algorithm::Dsa {
            return Err(Dsa);
        }
        if !key.is_encrypted() {
            return Ok(false);
        }
        // 3DES is named, but not built in.
        if key.cipher() != ssh_key::Cipher::TdesCbc
            && matches!(key.kdf(), ssh_key::Kdf::Bcrypt { rounds, .. }
                if (1..=MAX_BCRYPT_ROUNDS).contains(rounds))
        {
            Ok(true)
        } else {
            Err(UnsupportedEncryption)
        }
    }

    /// Classifies an OpenSSH key blob that `ssh_key::PrivateKey::from_bytes` rejected with
    /// `Error::Crypto` when the only violation is a `bcrypt` round count outside
    /// `1..=MAX_BCRYPT_ROUNDS` (such as `0` or above `ssh-key`'s own 1,048,576 cap). Validates
    /// the rest of the encrypted envelope so truncated, unaligned, or trailing-data blobs stay
    /// `NotAKey` and encrypted DSA keys still report `Dsa`.
    fn openssh_out_of_range_bcrypt_refusal(body: &[u8]) -> Option<ImportRefusal> {
        use ssh_key::encoding::{Decode, Decoder};
        let rest = body.strip_prefix(b"openssh-key-v1\0")?;
        let mut decoder = Decoder::new(rest).ok()?;
        let cipher = ssh_key::Cipher::decode(&mut decoder).ok()?;
        if cipher.is_none() {
            return None;
        }
        if ssh_key::KdfAlg::decode(&mut decoder).ok()? != ssh_key::KdfAlg::Bcrypt {
            return None;
        }
        let rounds = decoder
            .read_prefixed(|opts| {
                let _salt = Vec::<u8>::decode(opts)?;
                let rounds = u32::decode(opts)?;
                Ok::<_, ssh_key::encoding::Error>(rounds)
            })
            .ok()?;
        if (1..=MAX_BCRYPT_ROUNDS).contains(&rounds) {
            return None;
        }
        if usize::decode(&mut decoder).ok()? != 1 {
            return None;
        }
        let public_key = decoder
            .read_prefixed(ssh_key::public::KeyData::decode)
            .ok()?;
        let ciphertext = Vec::<u8>::decode(&mut decoder).ok()?;
        if ciphertext.len().checked_rem(cipher.block_size()) != Some(0) {
            return None;
        }
        if cipher.has_tag() {
            let mut tag = [0u8; 16];
            decoder.read(&mut tag).ok()?;
        }
        if !decoder.is_finished() {
            return None;
        }
        Some(if public_key.algorithm() == ssh_key::Algorithm::Dsa {
            Dsa
        } else {
            UnsupportedEncryption
        })
    }

    /// An encrypted PKCS#8 key, which this build opens with PBES2: PBKDF2
    /// over HMAC-SHA-2, and AES.
    fn pkcs8(der: &[u8]) -> Result<bool, ImportRefusal> {
        match pbes2_opens(der) {
            Some(true) => Ok(true),
            Some(false) => Err(UnsupportedEncryption),
            None => Err(NotAKey),
        }
    }

    /// Whether an `EncryptedPrivateKeyInfo` opens here; nothing when it
    /// isn't one.
    fn pbes2_opens(der: &[u8]) -> Option<bool> {
        let (info, _) = der_element(der, 0x30).filter(|(_, rest)| rest.is_empty())?;
        let (algorithm, data) = der_element(info, 0x30)?;
        der_element(data, 0x04)?;
        let (scheme, parameters) = der_element(algorithm, 0x06)?;
        if scheme != PBES2 {
            return Some(false);
        }
        let (parameters, _) = der_element(parameters, 0x30)?;
        let (kdf, cipher) = der_element(parameters, 0x30)?;
        let (cipher, _) = der_element(cipher, 0x30)?;
        let (cipher_oid, _) = der_element(cipher, 0x06)?;
        let (kdf_oid, kdf_parameters) = der_element(kdf, 0x06)?;
        if kdf_oid != PBKDF2 {
            return Some(false);
        }
        let (kdf_parameters, _) = der_element(kdf_parameters, 0x30)?;
        let (_salt, rest) = der_element(kdf_parameters, 0x04)?;
        let (iterations, rest) = der_element(rest, 0x02)?;
        let rest = der_element(rest, 0x02).map_or(rest, |(_key_length, rest)| rest);
        // With no PRF named, PBKDF2's is HMAC-SHA-1.
        let prf_oid = der_element(rest, 0x30)
            .and_then(|(prf, _)| der_element(prf, 0x06))
            .map(|(oid, _)| oid);
        // A positive, minimal INTEGER of at most four bytes.
        let iterations = (!matches!(iterations, [] | [0x80..=0xff, ..] | [0, 0..=0x7f, ..])
            && iterations.len() <= 4)
            .then(|| {
                iterations
                    .iter()
                    .fold(0, |count, byte| count << 8 | u64::from(*byte))
            });
        Some(
            prf_oid
                .and_then(|oid| oid.strip_prefix(HMAC_SHA2))
                .is_some_and(|last| matches!(last, [8..=11]))
                && cipher_oid
                    .strip_prefix(AES)
                    .is_some_and(|last| matches!(last, [2 | 22 | 42 | 6 | 46]))
                && iterations.is_some_and(|count| (1..=MAX_PBKDF2_ITERATIONS).contains(&count)),
        )
    }

    /// A PuTTY key, read as ssh-key reads it: a repeated header's last value
    /// counts. Version 2 derives its key with one SHA-1; version 3 with
    /// Argon2.
    fn putty(text: &str) -> Result<bool, ImportRefusal> {
        let mut lines = text.lines();
        let first = lines.next().unwrap_or_default();
        if first.ends_with(" ssh-dss") {
            return Err(Dsa);
        }
        let mut values = HashMap::new();
        while let Some(line) = lines.next() {
            let (name, value) = line.split_once(": ").ok_or(NotAKey)?;
            if name == "Public-Lines" || name == "Private-Lines" {
                let count: usize = value.parse().map_err(|_| NotAKey)?;
                if lines.by_ref().take(count).count() < count {
                    return Err(NotAKey);
                }
            } else if PUTTY_HEADERS.contains(&name) {
                values.insert(name, value);
            } else {
                return Err(NotAKey);
            }
        }
        match values.get("Encryption").copied() {
            None | Some("none") => return Ok(false),
            Some("aes256-cbc") => {}
            Some(_) => return Err(UnsupportedEncryption),
        }
        let number = |name: &str| {
            values
                .get(name)
                .and_then(|value| value.parse::<u32>().ok())
                .map_or(0, u64::from)
        };
        let (memory, passes, lanes) = (
            number("Argon2-Memory"),
            number("Argon2-Passes"),
            number("Argon2-Parallelism"),
        );
        if first.starts_with("PuTTY-User-Key-File-2:")
            || matches!(
                values.get("Key-Derivation").copied(),
                Some("Argon2i" | "Argon2d" | "Argon2id")
            ) && (1..=MAX_ARGON2_LANES).contains(&lanes)
                && (8 * lanes..=MAX_ARGON2_MEMORY_KIB).contains(&memory)
                && (1..=MAX_ARGON2_PASSES).contains(&passes)
                && memory * passes <= MAX_ARGON2_WORK_KIB
        {
            Ok(true)
        } else {
            Err(UnsupportedEncryption)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use ssh_key::LineEnding;
    use tntmux_testkit::DEVICE_KEY_COMMENT;

    #[test]
    fn os_randomness_fills_each_width() {
        let mut rng = OsRng;
        // Two draws agree only by chance (2^-64 and 2^-32).
        assert_ne!(rng.try_next_u64().unwrap(), rng.try_next_u64().unwrap());
        assert_ne!(rng.try_next_u32().unwrap(), rng.try_next_u32().unwrap());
    }

    #[test]
    fn generated_keys_are_fresh_ed25519_keys_that_round_trip() {
        let first = generate_ed25519(DEVICE_KEY_COMMENT).unwrap();
        let second = generate_ed25519(DEVICE_KEY_COMMENT).unwrap();
        assert_ne!(
            first.public_key().key_data(),
            second.public_key().key_data()
        );
        let line = first.public_key().to_openssh().unwrap();
        assert!(line.starts_with("ssh-ed25519 "), "{line}");
        assert!(line.ends_with(" tntmux-android"), "{line}");
        // The private key survives the OpenSSH encoding the app encrypts.
        let text = first.to_openssh(LineEnding::LF).unwrap();
        let back = PrivateKey::from_openssh(text.as_bytes()).unwrap();
        assert_eq!(back.public_key(), first.public_key());
        assert!(!back.is_encrypted());
    }

    #[cfg(feature = "transport-russh")]
    mod import {
        use super::super::*;
        use ssh_key::LineEnding;

        macro_rules! fixture {
            ($name:literal) => {
                include_str!(concat!("../tests/fixtures/import-keys/", $name))
            };
        }

        fn openssh(key: &PrivateKey) -> String {
            key.to_openssh(LineEnding::LF).unwrap().to_string()
        }

        fn random(algorithm: Algorithm) -> PrivateKey {
            let mut key = PrivateKey::random(&mut OsRng, algorithm).unwrap();
            key.set_comment("test words");
            key
        }

        #[test]
        fn each_format_reads_back_the_same_key() {
            for algorithm in [
                Algorithm::Ed25519,
                Algorithm::Ecdsa {
                    curve: ssh_key::EcdsaCurve::NistP256,
                },
                Algorithm::Ecdsa {
                    curve: ssh_key::EcdsaCurve::NistP384,
                },
                Algorithm::Ecdsa {
                    curve: ssh_key::EcdsaCurve::NistP521,
                },
            ] {
                let key = random(algorithm.clone());
                let plain = parse_private_key(&openssh(&key), None).unwrap();
                assert_eq!(
                    plain.public_key().key_data(),
                    key.public_key().key_data(),
                    "{algorithm}"
                );
                assert_eq!(plain.comment().to_string(), "test words");
                // A passphrase given for a plain key is ignored.
                assert!(parse_private_key(&openssh(&key), Some("unused")).is_ok());

                let encrypted = key.encrypt(&mut OsRng, "test words").unwrap();
                let back = parse_private_key(&openssh(&encrypted), Some("test words")).unwrap();
                assert_eq!(
                    back.public_key().key_data(),
                    key.public_key().key_data(),
                    "{algorithm}"
                );
                assert!(!back.is_encrypted());

                let mut pkcs8 = Vec::new();
                russh::keys::encode_pkcs8_pem(&key, &mut pkcs8).unwrap();
                let pkcs8 = String::from_utf8(pkcs8).unwrap();
                let back = parse_private_key(&pkcs8, None).unwrap();
                assert_eq!(
                    back.public_key().key_data(),
                    key.public_key().key_data(),
                    "{algorithm}"
                );
                assert!(parse_private_key(&pkcs8, Some("unused")).is_ok());

                let mut sealed = Vec::new();
                russh::keys::encode_pkcs8_pem_encrypted(&key, b"test words", 2, &mut sealed)
                    .unwrap();
                let sealed = String::from_utf8(sealed).unwrap();
                let back = parse_private_key(&sealed, Some("test words")).unwrap();
                assert_eq!(
                    back.public_key().key_data(),
                    key.public_key().key_data(),
                    "{algorithm}"
                );
                assert_eq!(
                    parse_private_key(&sealed, None),
                    Err(ImportRefusal::PassphraseNeeded)
                );
                assert_eq!(
                    parse_private_key(&sealed, Some("other")),
                    Err(ImportRefusal::WrongPassphrase)
                );
            }
        }

        #[test]
        fn pem_and_putty_keys_read_with_their_passphrases() {
            let pkcs1 = parse_private_key(fixture!("rsa2048-pkcs1.pem"), None).unwrap();
            assert_eq!(rsa_bits(pkcs1.public_key()), 2048);
            let aes = parse_private_key(fixture!("rsa2048-pkcs1-aes128.pem"), Some("test words"))
                .unwrap();
            assert_eq!(aes.public_key().key_data(), pkcs1.public_key().key_data());
            let sec1 = parse_private_key(fixture!("ec-p256-sec1.pem"), None).unwrap();
            assert_eq!(
                sec1.algorithm(),
                Algorithm::Ecdsa {
                    curve: ssh_key::EcdsaCurve::NistP256
                }
            );
            // A passphrase given for a plain key is ignored.
            assert!(parse_private_key(fixture!("ec-p256-sec1.pem"), Some("unused")).is_ok());
            let pkcs8 = parse_private_key(fixture!("ec-p256-pkcs8-aes128.pem"), Some("test words"))
                .unwrap();
            assert_eq!(pkcs8.public_key().key_data(), sec1.public_key().key_data());
            let rsa3072 = parse_private_key(fixture!("rsa3072-openssh"), None).unwrap();
            assert_eq!(rsa_bits(rsa3072.public_key()), 3072);

            let ppk = parse_private_key(fixture!("ed25519.ppk"), None).unwrap();
            let ppk_encrypted =
                parse_private_key(fixture!("ed25519-enc-123.ppk"), Some("123")).unwrap();
            assert_eq!(ppk.algorithm(), Algorithm::Ed25519);
            assert_eq!(ppk_encrypted.algorithm(), Algorithm::Ed25519);
            // Version 2 derives its key with SHA-1, not Argon2.
            let ppk2 = parse_private_key(fixture!("rsa3072-enc-123.ppk2"), Some("123")).unwrap();
            assert_eq!(rsa_bits(ppk2.public_key()), 3072);
            let blank_lines_first = format!("\n\n{}", fixture!("ed25519.ppk"));
            assert!(parse_private_key(&blank_lines_first, None).is_ok());
        }

        /// `encrypted`'s OpenSSH text with its header's cipher and key
        /// derivation replaced.
        fn with_header(encrypted: &PrivateKey, cipher: &str, kdf: &str, options: &[u8]) -> String {
            use ssh_key::encoding::{Decode, Decoder, Encode};
            let bytes = encrypted.to_bytes().unwrap();
            let (magic, rest) = bytes.split_at(15);
            let mut decoder = Decoder::new(rest).unwrap();
            String::decode(&mut decoder).unwrap();
            String::decode(&mut decoder).unwrap();
            Vec::<u8>::decode(&mut decoder).unwrap();
            let consumed = rest.len() - decoder.remaining_len();
            let mut body = magic.to_vec();
            cipher.encode(&mut body).unwrap();
            kdf.encode(&mut body).unwrap();
            options.encode(&mut body).unwrap();
            body.extend_from_slice(&rest[consumed..]);
            pem("OPENSSH PRIVATE KEY", &body)
        }

        fn bcrypt_options(rounds: u32) -> Vec<u8> {
            use ssh_key::encoding::Encode;
            let mut options = Vec::new();
            [7u8; 16].as_slice().encode(&mut options).unwrap();
            rounds.encode(&mut options).unwrap();
            options
        }

        /// PEM wrapped at 64 columns, where OpenSSH wraps at 70.
        fn pem(label: &str, body: &[u8]) -> String {
            use ssh_key::encoding::base64::{Base64, Encoding as _};
            let text = Base64::encode_string(body);
            let lines: Vec<&str> = text
                .as_bytes()
                .chunks(64)
                .map(|line| std::str::from_utf8(line).unwrap())
                .collect();
            format!(
                "-----BEGIN {label}-----\n{}\n-----END {label}-----\n",
                lines.join("\n")
            )
        }

        #[test]
        fn encryption_is_read_from_the_key_block_however_the_file_is_laid_out() {
            let key = random(Algorithm::Ed25519);
            let encrypted = key.encrypt(&mut OsRng, "test words").unwrap();
            let canonical = pem("OPENSSH PRIVATE KEY", &encrypted.to_bytes().unwrap());
            // CRLF, a leading blank line, indented and space-padded lines,
            // and a certificate ahead of the key.
            let loose = format!(
                "\r\n-----BEGIN CERTIFICATE-----\r\nAAAA\r\n-----END CERTIFICATE-----\r\n{}",
                canonical
                    .lines()
                    .map(|line| format!("  {line} \r\n"))
                    .collect::<String>()
            );
            assert_eq!(
                parse_private_key(&loose, None),
                Err(ImportRefusal::PassphraseNeeded)
            );
            let back = parse_private_key(&loose, Some("test words")).unwrap();
            assert_eq!(back.public_key().key_data(), key.public_key().key_data());
            let bundle = format!(
                "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n{}",
                fixture!("ec-p256-pkcs8-aes128.pem")
            );
            assert!(parse_private_key(&bundle, Some("test words")).is_ok());
            // A byte-order mark, trailing blank lines, and a missing END line.
            let marked = format!("\u{feff}{}\n\n", fixture!("ed25519.ppk"));
            assert!(parse_private_key(&marked, None).is_ok());
            for (text, passphrase) in [
                (fixture!("rsa2048-pkcs1.pem"), None),
                (fixture!("rsa2048-pkcs1-aes128.pem"), Some("test words")),
            ] {
                let unended = text.trim_end().rsplit_once('\n').unwrap().0;
                assert!(parse_private_key(unended, passphrase).is_ok(), "{unended}");
            }

            // The algorithm comes from the key, not the comment.
            let mut named = random(Algorithm::Ed25519);
            named.set_comment("ssh-dss");
            assert!(parse_private_key(&openssh(&named), None).is_ok());

            // A damaged file isn't a key, whether or not a passphrase is given.
            let mut lines: Vec<&str> = canonical.lines().collect();
            lines.remove(lines.len() - 2);
            let truncated = lines.join("\n");
            // Cut mid-block: a whole block missing shows only once decrypted.
            let mut aes = fixture!("rsa2048-pkcs1-aes128.pem")
                .lines()
                .collect::<Vec<_>>();
            let last_body = aes.len() - 2;
            aes[last_body] = &aes[last_body][..4];
            let aes_truncated = aes.join("\n");
            let aes_bad_iv =
                fixture!("rsa2048-pkcs1-aes128.pem").replace("AES-128-CBC,", "AES-128-CBC,0");
            let trailing = pem(
                "ENCRYPTED PRIVATE KEY",
                &[pbes2_info(&[8, 0]), vec![0; 3]].concat(),
            );
            let block = |label: &str, body: &str| {
                format!("-----BEGIN {label}-----\n{body}\n-----END {label}-----\n")
            };
            for (text, passphrase) in [
                (truncated.as_str(), None),
                (&truncated, Some("test words")),
                (&aes_truncated, Some("test words")),
                (&aes_bad_iv, Some("test words")),
                (&block("OPENSSH PRIVATE KEY", "!!!!"), None),
                (&block("OPENSSH PRIVATE KEY", "AAAA"), None),
                (&block("OPENSSH PRIVATE KEY", "A"), None),
                (&block("ENCRYPTED PRIVATE KEY", "AAAA"), Some("test words")),
                ("-----BEGIN PRIVATE KEY-----\nAAAA\n", None),
                (&trailing, Some("test words")),
                (
                    "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n",
                    None,
                ),
            ] {
                assert_eq!(
                    parse_private_key(text, passphrase),
                    Err(ImportRefusal::NotAKey),
                    "{text}"
                );
            }
        }

        /// An `EncryptedPrivateKeyInfo` with PBES2, PBKDF2 over
        /// HMAC-SHA-256 with `iterations`, AES-128-CBC and a dummy
        /// ciphertext.
        fn pbes2_info(iterations: &[u8]) -> Vec<u8> {
            fn der(tag: u8, parts: &[&[u8]]) -> Vec<u8> {
                let contents = parts.concat();
                let mut out = vec![tag];
                match contents.len() {
                    length @ 0..0x80 => out.push(length as u8),
                    length => out.extend([0x82, (length >> 8) as u8, length as u8]),
                }
                out.extend(contents);
                out
            }
            let oid = |bytes: &[u8]| der(0x06, &[bytes]);
            let pbkdf2 = der(
                0x30,
                &[
                    &oid(&[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x05, 0x0c]),
                    &der(
                        0x30,
                        &[
                            &der(0x04, &[&[1; 8]]),
                            &der(0x02, &[iterations]),
                            &der(
                                0x30,
                                &[
                                    &oid(&[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x02, 0x09]),
                                    &[5, 0],
                                ],
                            ),
                        ],
                    ),
                ],
            );
            let aes = der(
                0x30,
                &[
                    &oid(&[0x60, 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x01, 0x02]),
                    &der(0x04, &[&[0; 16]]),
                ],
            );
            let pbes2 = der(
                0x30,
                &[
                    &oid(&[0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x05, 0x0d]),
                    &der(0x30, &[&pbkdf2, &aes]),
                ],
            );
            der(0x30, &[&pbes2, &der(0x04, &[&[0; 160]])])
        }

        #[test]
        fn costly_or_unknown_encryption_is_refused_before_any_derivation() {
            use ImportRefusal::*;
            let check = |text: &str| headers::check(text).map(|checked| checked.encrypted);
            let encrypted = random(Algorithm::Ed25519)
                .encrypt(&mut OsRng, "test words")
                .unwrap();
            let rounds =
                |rounds| with_header(&encrypted, "aes256-ctr", "bcrypt", &bcrypt_options(rounds));
            assert_eq!(check(&rounds(headers::MAX_BCRYPT_ROUNDS)), Ok(true));
            assert_eq!(
                check(&rounds(headers::MAX_BCRYPT_ROUNDS + 1)),
                Err(UnsupportedEncryption)
            );
            // Above ssh-key's own 1,048,576 cap still reports unsupported encryption.
            assert_eq!(check(&rounds((1 << 20) + 1)), Err(UnsupportedEncryption));
            assert_eq!(check(&rounds(0)), Err(UnsupportedEncryption));
            // Damaged OpenSSH envelopes with out-of-range bcrypt rounds stay NotAKey.
            {
                use ssh_key::encoding::Encode;
                use ssh_key::encoding::base64::{Base64, Encoding as _};
                for r in [0, headers::MAX_BCRYPT_ROUNDS + 1, (1 << 20) + 1] {
                    let valid = rounds(r);
                    let raw = Base64::decode_vec(
                        &valid
                            .lines()
                            .filter(|l| !l.starts_with("-----"))
                            .collect::<String>(),
                    )
                    .unwrap();
                    let truncated = pem("OPENSSH PRIVATE KEY", &raw[..raw.len() - 1]);
                    assert_eq!(check(&truncated), Err(NotAKey), "truncated rounds={r}");
                    let mut trailing = raw.clone();
                    trailing.push(0);
                    assert_eq!(
                        check(&pem("OPENSSH PRIVATE KEY", &trailing)),
                        Err(NotAKey),
                        "trailing rounds={r}"
                    );
                }
                // Encrypted DSA OpenSSH keys still report Dsa before encryption checks.
                let dsa = PrivateKey::from_openssh(fixture!("dsa1024-openssh")).unwrap();
                let mut dsa_pub = Vec::new();
                dsa.public_key().key_data().encode(&mut dsa_pub).unwrap();
                for r in [0, (1 << 20) + 1] {
                    let mut blob = b"openssh-key-v1\0".to_vec();
                    "aes256-ctr".encode(&mut blob).unwrap();
                    "bcrypt".encode(&mut blob).unwrap();
                    bcrypt_options(r).encode(&mut blob).unwrap();
                    1u32.encode(&mut blob).unwrap();
                    dsa_pub.encode(&mut blob).unwrap();
                    [0u8; 16].as_slice().encode(&mut blob).unwrap();
                    assert_eq!(
                        check(&pem("OPENSSH PRIVATE KEY", &blob)),
                        Err(Dsa),
                        "dsa rounds={r}"
                    );
                }
                // Unaligned ciphertext and missing AEAD tag with out-of-range rounds stay NotAKey.
                let mut ed_pub = Vec::new();
                encrypted
                    .public_key()
                    .key_data()
                    .encode(&mut ed_pub)
                    .unwrap();
                let make_blob = |cipher: &str, r: u32, ct: &[u8], tag: Option<&[u8]>| {
                    let mut blob = b"openssh-key-v1\0".to_vec();
                    cipher.encode(&mut blob).unwrap();
                    "bcrypt".encode(&mut blob).unwrap();
                    bcrypt_options(r).encode(&mut blob).unwrap();
                    1u32.encode(&mut blob).unwrap();
                    ed_pub.encode(&mut blob).unwrap();
                    ct.encode(&mut blob).unwrap();
                    if let Some(tag) = tag {
                        blob.extend_from_slice(tag);
                    }
                    pem("OPENSSH PRIVATE KEY", &blob)
                };
                for r in [0, 16, headers::MAX_BCRYPT_ROUNDS + 1, (1 << 20) + 1] {
                    assert_eq!(
                        check(&make_blob("aes256-ctr", r, &[0u8; 15], None)),
                        Err(NotAKey),
                        "unaligned ct rounds={r}"
                    );
                }
                // `nkeys != 1` with out-of-range rounds stays NotAKey.
                {
                    let mut blob = b"openssh-key-v1\0".to_vec();
                    "aes256-ctr".encode(&mut blob).unwrap();
                    "bcrypt".encode(&mut blob).unwrap();
                    bcrypt_options(0).encode(&mut blob).unwrap();
                    2u32.encode(&mut blob).unwrap();
                    ed_pub.encode(&mut blob).unwrap();
                    [0u8; 16].as_slice().encode(&mut blob).unwrap();
                    assert_eq!(check(&pem("OPENSSH PRIVATE KEY", &blob)), Err(NotAKey));
                }
                // Non-bcrypt KDF with unaligned ciphertext (`Error::Crypto`) stays NotAKey.
                {
                    let mut blob = b"openssh-key-v1\0".to_vec();
                    "aes256-ctr".encode(&mut blob).unwrap();
                    "none".encode(&mut blob).unwrap();
                    [0u8; 0].as_slice().encode(&mut blob).unwrap();
                    1u32.encode(&mut blob).unwrap();
                    ed_pub.encode(&mut blob).unwrap();
                    [0u8; 15].as_slice().encode(&mut blob).unwrap();
                    assert_eq!(check(&pem("OPENSSH PRIVATE KEY", &blob)), Err(NotAKey));
                }
                // Corrupted unencrypted Ed25519 key (private seed != pubkey -> `Error::Crypto`) stays NotAKey.
                {
                    let mut raw = random(Algorithm::Ed25519).to_bytes().unwrap().to_vec();
                    let needle = b"ssh-ed25519";
                    let second = raw
                        .windows(needle.len())
                        .rposition(|w| w == needle)
                        .unwrap();
                    raw[second + needle.len() + 4 + 32 + 4] ^= 0xff;
                    assert_eq!(
                        ssh_key::PrivateKey::from_bytes(&raw),
                        Err(ssh_key::Error::Crypto)
                    );
                    assert_eq!(check(&pem("OPENSSH PRIVATE KEY", &raw)), Err(NotAKey));
                }
                assert_eq!(
                    check(&make_blob(
                        "chacha20-poly1305@openssh.com",
                        0,
                        &[0u8; 8],
                        Some(&[0u8; 16])
                    )),
                    Err(UnsupportedEncryption)
                );
                assert_eq!(
                    check(&make_blob(
                        "chacha20-poly1305@openssh.com",
                        0,
                        &[0u8; 8],
                        None
                    )),
                    Err(NotAKey)
                );
            }
            let options = bcrypt_options(16);
            assert_eq!(
                check(&with_header(&encrypted, "3des-cbc", "bcrypt", &options)),
                Err(UnsupportedEncryption)
            );
            // Names OpenSSH never writes don't parse at all.
            for (cipher, kdf, options) in [
                ("rot13", "bcrypt", options.as_slice()),
                ("aes256-ctr", "scrypt", &options),
                ("aes256-ctr", "bcrypt", &[]),
            ] {
                assert_eq!(
                    check(&with_header(&encrypted, cipher, kdf, options)),
                    Err(NotAKey)
                );
            }
            // Within the caps the header passes, and the passphrase then fails
            // against the salt the test wrote.
            assert_eq!(
                parse_private_key(&rounds(1), Some("test words")),
                Err(WrongPassphrase)
            );

            let info = |iterations: &[u8]| pem("ENCRYPTED PRIVATE KEY", &pbes2_info(iterations));
            assert_eq!(check(&info(&[0x1e, 0x84, 0x80])), Ok(true)); // 2,000,000
            assert_eq!(
                parse_private_key(&info(&[8, 0]), Some("test words")),
                Err(WrongPassphrase)
            );
            for iterations in [
                &[0x1e, 0x84, 0x81][..], // one over
                &[0],
                &[],
                &[0xff],
                &[0, 1],
                &[0, 0x80, 0, 0, 0],
            ] {
                assert_eq!(
                    check(&info(iterations)),
                    Err(UnsupportedEncryption),
                    "{iterations:?}"
                );
            }
            for text in [
                fixture!("ec-p256-sec1-aes128.pem"),
                fixture!("ec-p256-pkcs8-scrypt.pem"),
                fixture!("ec-p256-pkcs8-iter3m.pem"),
                fixture!("ec-p256-pkcs8-sha1prf.pem"),
                fixture!("ec-p256-pkcs8-pbes1.pem"),
                fixture!("ec-p256-pkcs8-des3.pem"),
            ] {
                for passphrase in [None, Some("test words")] {
                    assert_eq!(
                        parse_private_key(text, passphrase),
                        Err(UnsupportedEncryption),
                        "{text}"
                    );
                }
            }
            // Another key block inside a checked one isn't a key: russh would
            // read the inner one's encryption, unchecked.
            let legacy = fixture!("rsa2048-pkcs1-aes128.pem");
            let header_end = legacy.find("\n\n").unwrap() + 2;
            for inner in [fixture!("ec-p256-pkcs8-scrypt.pem"), &rounds(u32::MAX)] {
                let nested = format!("{}{inner}{}", &legacy[..header_end], &legacy[header_end..]);
                assert_eq!(parse_private_key(&nested, Some("test words")), Err(NotAKey));
            }

            let putty = fixture!("ed25519-enc-123.ppk");
            let memory = headers::MAX_ARGON2_MEMORY_KIB;
            let at_cap = putty
                .replace("Argon2-Memory: 8192", &format!("Argon2-Memory: {memory}"))
                .replace(
                    "Argon2-Passes: 34",
                    &format!("Argon2-Passes: {}", headers::MAX_ARGON2_WORK_KIB / memory),
                )
                .replace(
                    "Argon2-Parallelism: 1",
                    &format!("Argon2-Parallelism: {}", headers::MAX_ARGON2_LANES),
                );
            assert_eq!(check(&at_cap), Ok(true));
            let passes = (headers::MAX_ARGON2_WORK_KIB / 8192 + 1).to_string();
            let lanes = (headers::MAX_ARGON2_LANES + 1).to_string();
            for (from, to) in [
                (
                    "Argon2-Memory: 8192",
                    format!("Argon2-Memory: {}", memory + 1),
                ),
                ("Argon2-Memory: 8192", "Argon2-Memory: 7".into()),
                ("Argon2-Memory: 8192", "Argon2-Memory: lots".into()),
                ("Argon2-Passes: 34", format!("Argon2-Passes: {passes}")),
                ("Argon2-Passes: 34", "Argon2-Passes: 0".into()),
                (
                    "Argon2-Parallelism: 1",
                    format!("Argon2-Parallelism: {lanes}"),
                ),
                ("Argon2-Parallelism: 1", "Argon2-Parallelism: 0".into()),
                ("Key-Derivation: Argon2id", "Key-Derivation: scrypt".into()),
                ("Encryption: aes256-cbc", "Encryption: aes128-cbc".into()),
            ] {
                let text = putty.replace(from, &to);
                assert_eq!(check(&text), Err(UnsupportedEncryption), "{to}");
            }
            // ssh-key's PPK v3 pass cap (1024) applies even when memory * passes fits MAX_ARGON2_WORK_KIB.
            let small_mem_at_pass_cap = putty
                .replace("Argon2-Memory: 8192", "Argon2-Memory: 1024")
                .replace(
                    "Argon2-Passes: 34",
                    &format!("Argon2-Passes: {}", headers::MAX_ARGON2_PASSES),
                );
            assert_eq!(check(&small_mem_at_pass_cap), Ok(true));
            let small_mem_over_pass_cap = putty
                .replace("Argon2-Memory: 8192", "Argon2-Memory: 1024")
                .replace(
                    "Argon2-Passes: 34",
                    &format!("Argon2-Passes: {}", headers::MAX_ARGON2_PASSES + 1),
                );
            assert_eq!(check(&small_mem_over_pass_cap), Err(UnsupportedEncryption));
            // ssh-key reads a repeated header's last value.
            let repeated = format!("{putty}Argon2-Memory: 4194304\nArgon2-Passes: 1\n");
            assert_eq!(check(&repeated), Err(UnsupportedEncryption));
            for broken in [
                putty.replace("Private-Lines: 1", "Private-Lines: 9"),
                putty.replace("Private-Lines: 1", "Private-Lines: many"),
                format!("{putty}not a header\n"),
                format!("{putty}X-Note: hi\n"),
                putty.replace("Public-Lines", "Other-Lines"),
            ] {
                assert_eq!(check(&broken), Err(NotAKey), "{broken}");
            }
        }

        #[test]
        fn each_refusal_says_why() {
            use ImportRefusal::*;
            let cases: [(&str, Option<&str>, ImportRefusal); 9] = [
                (fixture!("rsa2048-pkcs1-aes128.pem"), None, PassphraseNeeded),
                (
                    fixture!("rsa2048-pkcs1-aes128.pem"),
                    Some("other"),
                    WrongPassphrase,
                ),
                (
                    fixture!("rsa2048-pkcs1-des3.pem"),
                    Some("test words"),
                    UnsupportedEncryption,
                ),
                (fixture!("ed25519-enc-123.ppk"), None, PassphraseNeeded),
                (fixture!("ed25519-enc-123.ppk"), Some(""), PassphraseNeeded),
                (fixture!("rsa1024-pkcs1.pem"), None, RsaSize { bits: 1024 }),
                (fixture!("dsa1024-openssh"), None, Dsa),
                (
                    "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIB3faJVLBInJmVX5wFSJDVwCPdb0h5rq/hUZKPvOu5DK test",
                    None,
                    NotAKey,
                ),
                (
                    "-----BEGIN DSA PRIVATE KEY-----\nAAAA\n-----END DSA PRIVATE KEY-----\n",
                    None,
                    Dsa,
                ),
            ];
            for (text, passphrase, refusal) in cases {
                assert_eq!(
                    parse_private_key(text, passphrase),
                    Err(refusal.clone()),
                    "{refusal:?}"
                );
            }
            assert_eq!(
                parse_private_key(&"A".repeat(MAX_KEY_FILE_BYTES + 1), None),
                Err(NotAKey)
            );
            let encrypted = random(Algorithm::Ed25519)
                .encrypt(&mut OsRng, "test words")
                .unwrap();
            assert_eq!(
                parse_private_key(&openssh(&encrypted), None),
                Err(PassphraseNeeded)
            );
            assert_eq!(
                parse_private_key(&openssh(&encrypted), Some("other")),
                Err(WrongPassphrase)
            );
            let putty_dsa = "PuTTY-User-Key-File-3: ssh-dss\nEncryption: none\n";
            assert_eq!(parse_private_key(putty_dsa, None), Err(Dsa));
            // PKCS#8 names its algorithm only inside, once decrypted.
            assert_eq!(
                parse_private_key(fixture!("dsa1024-pkcs8-enc.pem"), None),
                Err(PassphraseNeeded)
            );
            assert_eq!(
                parse_private_key(fixture!("dsa1024-pkcs8-enc.pem"), Some("test words")),
                Err(Dsa)
            );
            assert_eq!(
                parse_private_key(fixture!("ed448-pkcs8.pem"), None),
                Err(Unsupported {
                    algorithm: "Ed448".into()
                })
            );
            assert_eq!(
                parse_private_key(fixture!("ec-secp256k1-sec1.pem"), None),
                Err(Unsupported {
                    algorithm: "1.3.132.0.10".into()
                })
            );
        }

        #[test]
        fn only_hardware_holdable_types_and_sizes_import() {
            let security_key = PrivateKey::new(
                ssh_key::private::KeypairData::SkEd25519(
                    ssh_key::private::SkEd25519::new(
                        ssh_key::public::SkEd25519::new(Ed25519PublicKey([7; 32]), "ssh:"),
                        0,
                        vec![1, 2, 3],
                    )
                    .unwrap(),
                ),
                "fido",
            )
            .unwrap();
            assert_eq!(importable(&security_key), Err(ImportRefusal::SecurityKey));
            assert_eq!(rsa_bits(security_key.public_key()), 0);
            let text = openssh(&security_key);
            assert_eq!(
                parse_private_key(&text, None),
                Err(ImportRefusal::SecurityKey)
            );
            assert_eq!(
                importable(
                    &PrivateKey::new(
                        ssh_key::private::KeypairData::Other(ssh_key::private::OpaqueKeypair::new(
                            vec![1],
                            ssh_key::public::OpaquePublicKey::new(
                                vec![2],
                                Algorithm::new("x-test@example.com").unwrap()
                            ),
                        )),
                        "",
                    )
                    .unwrap()
                ),
                Err(ImportRefusal::Unsupported {
                    algorithm: "x-test@example.com".into()
                })
            );
        }
    }

    #[test]
    fn a_held_keys_raw_public_half_is_its_ssh_public_key() {
        let key = generate_ed25519("").unwrap();
        let KeyData::Ed25519(raw) = key.public_key().key_data() else {
            panic!("not Ed25519");
        };
        let public = ed25519_public_key(&raw.0, DEVICE_KEY_COMMENT).unwrap();
        assert_eq!(public.key_data(), key.public_key().key_data());
        assert_eq!(public.comment().to_string(), DEVICE_KEY_COMMENT);
        for wrong in [&raw.0[..31], &[0; 33][..], &[]] {
            assert!(ed25519_public_key(wrong, "").is_err());
        }
    }
}
