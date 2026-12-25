//! Adapts the app's credential callbacks to the SSH transport.

use std::sync::{Arc, RwLock};

use tntmux_core::ssh_key;
use tntmux_core::transport::{
    CredentialError, CredentialKey, Credentials, KeyHolding as CoreKeyHolding, Password,
};

#[cfg(doc)]
use crate::{TntmuxCore, TntmuxError};

/// Why the app couldn't hand over a saved secret.
///
/// When [`CredentialSource::password`] fails, or [`CredentialSource::key`] fails for the host's
/// own key, the connect stops with [`TntmuxError::CredentialUnavailable`]. When `key` fails for
/// the device key, the auth chain skips that key. A failed `sign` or `unseal` fails that key's
/// attempt, and the chain goes on.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Error)]
pub enum CredentialFailure {
    /// Gone for good (its Keystore key or ciphertext is lost): only the user
    /// can replace it.
    Lost,
    /// Not available now (a busy keystore): a retry may succeed.
    Busy,
}

impl std::fmt::Display for CredentialFailure {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Lost => write!(f, "lost"),
            Self::Busy => write!(f, "busy"),
        }
    }
}

impl std::error::Error for CredentialFailure {}

/// Anything else the app's source throws is treated as a busy keystore: the
/// connect fails now and a retry asks again.
impl From<uniffi::UnexpectedUniFFICallbackError> for CredentialFailure {
    fn from(_: uniffi::UnexpectedUniFFICallbackError) -> Self {
        Self::Busy
    }
}

/// How the app holds a key's private half.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyHolding {
    /// The Android Keystore holds it and signs with it; it never leaves.
    Held,
    /// Encrypted with a Keystore key, where the Keystore can't hold the key
    /// itself; decrypted for each signature.
    Sealed,
}

impl From<KeyHolding> for CoreKeyHolding {
    fn from(holding: KeyHolding) -> Self {
        match holding {
            KeyHolding::Held => Self::Held,
            KeyHolding::Sealed => Self::Sealed,
        }
    }
}

/// A key the app holds: its public half, an OpenSSH public-key line, and how
/// the private half is held.
#[derive(uniffi::Record, Debug, Clone, PartialEq, Eq)]
pub struct SavedKey {
    /// The OpenSSH public-key line. One that doesn't parse counts as a lost key.
    pub public_key: String,
    /// How the app holds the key's private half.
    pub holding: KeyHolding,
}

/// The app's saved secrets, which the auth chain asks for on demand.
///
/// Set it with [`TntmuxCore::set_credential_source`]. The core calls it synchronously, on the
/// thread that called the connecting method, and only when the auth chain reaches the method
/// that needs the secret. Each method must never call back into the core. A method fails with a
/// typed [`CredentialFailure`]; any other exception counts as [`CredentialFailure::Busy`].
#[uniffi::export(with_foreign)]
pub trait CredentialSource: Send + Sync {
    /// Returns the saved password for `password_id`, or `None` when none is saved.
    fn password(&self, password_id: String) -> Result<Option<String>, CredentialFailure>;
    /// Returns the key `key_id` (`"device"` is the device key), or `None` when there's none.
    /// Nothing secret: the core asks for a signature only once the server accepts this public
    /// key.
    fn key(&self, key_id: String) -> Result<Option<SavedKey>, CredentialFailure>;
    /// Returns a held key's signature of `data`, raw as the Keystore gives it: 64
    /// bytes for `ssh-ed25519`, PKCS#1 v1.5 with SHA-256 or SHA-512 for
    /// `rsa-sha2-256` and `rsa-sha2-512`, and DER for `ecdsa-sha2-nistp256`
    /// (SHA-256), `-nistp384` (SHA-384) and `-nistp521` (SHA-512).
    /// `algorithm` is the SSH signature algorithm.
    fn sign(
        &self,
        key_id: String,
        algorithm: String,
        data: Vec<u8>,
    ) -> Result<Vec<u8>, CredentialFailure>;
    /// Returns a sealed key's private half, OpenSSH-encoded and unencrypted, for one
    /// signature. The core wipes its own copy once it has parsed the key.
    fn unseal(&self, key_id: String) -> Result<Vec<u8>, CredentialFailure>;
}

fn credential_error(failure: CredentialFailure) -> CredentialError {
    match failure {
        CredentialFailure::Lost => CredentialError::Lost,
        CredentialFailure::Busy => CredentialError::Busy,
    }
}

/// Hands the auth chain's requests to the app's source, which is set after
/// the core is built. Until then nothing is saved.
#[derive(Default)]
pub(super) struct CredentialRelay {
    pub(super) source: RwLock<Option<Arc<dyn CredentialSource>>>,
}

impl CredentialRelay {
    fn source(&self) -> Option<Arc<dyn CredentialSource>> {
        self.source.read().ok().and_then(|slot| slot.clone())
    }
}

impl Credentials for CredentialRelay {
    fn password(&self, password_id: &str) -> Result<Option<Password>, CredentialError> {
        let Some(source) = self.source() else {
            return Ok(None);
        };
        source
            .password(password_id.into())
            .map(|password| password.map(Password::new))
            .map_err(credential_error)
    }

    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        let Some(source) = self.source() else {
            return Ok(None);
        };
        let Some(saved) = source.key(key_id.into()).map_err(credential_error)? else {
            return Ok(None);
        };
        // A stored public half that doesn't parse is as good as lost.
        let public_key = ssh_key::PublicKey::from_openssh(&saved.public_key)
            .map_err(|_| CredentialError::Lost)?;
        Ok(Some(CredentialKey {
            public_key,
            holding: saved.holding.into(),
        }))
    }

    fn sign(&self, key_id: &str, algorithm: &str, data: &[u8]) -> Result<Vec<u8>, CredentialError> {
        // The chain signs only with a key it was given, so a source exists.
        let source = self.source().ok_or(CredentialError::Lost)?;
        source
            .sign(key_id.into(), algorithm.into(), data.to_vec())
            .map_err(credential_error)
    }

    fn unseal(&self, key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError> {
        let source = self.source().ok_or(CredentialError::Lost)?;
        let mut encoded = source.unseal(key_id.into()).map_err(credential_error)?;
        // ssh-key wipes the parsed key's material when it drops. This copy is
        // wiped too, as far as it can be: the bindings' and Kotlin's can't be.
        let parsed = ssh_key::PrivateKey::from_openssh(&encoded);
        encoded.fill(0);
        std::hint::black_box(&encoded);
        match parsed {
            Ok(key) if !key.is_encrypted() => Ok(key),
            _ => Err(CredentialError::Lost),
        }
    }
}
