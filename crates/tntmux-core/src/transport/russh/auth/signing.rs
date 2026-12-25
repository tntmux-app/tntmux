//! Signatures from held and sealed credentials.

use std::future::Future;
use std::sync::Arc;

use russh::keys::HashAlg;
use russh::keys::agent::AgentIdentity;

use crate::keys::der_element;
use crate::transport::russh::handshake::HandshakeClock;
use crate::transport::{CredentialError, Credentials, KeyHolding};

/// Signs with a key the credentials hold, inside `auth_sign`, which russh
/// calls only once the server accepts the key: a host without the key
/// installed costs no keystore work, and no secret crosses the FFI.
pub(super) struct CredentialSigner<'a> {
    pub(super) credentials: &'a dyn Credentials,
    pub(super) key_id: &'a str,
    pub(super) holding: KeyHolding,
    pub(super) clock: Arc<HandshakeClock>,
}

/// Why a [`CredentialSigner`] signature wasn't made. Either way the attempt
/// fails and the chain moves on.
#[derive(Debug, PartialEq, Eq)]
pub(super) enum CredentialSignError {
    /// The session ended.
    Session,
    /// The credentials couldn't hand over the key or its signature.
    Credential,
    /// The key, or the signature the keystore gave, isn't usable.
    Key,
}

impl From<russh::SendError> for CredentialSignError {
    fn from(_: russh::SendError) -> Self {
        Self::Session
    }
}

impl From<CredentialError> for CredentialSignError {
    fn from(_: CredentialError) -> Self {
        Self::Credential
    }
}

impl From<ssh_key::Error> for CredentialSignError {
    fn from(_: ssh_key::Error) -> Self {
        Self::Key
    }
}

impl russh::Signer for CredentialSigner<'_> {
    type Error = CredentialSignError;

    fn auth_sign(
        &mut self,
        key: &AgentIdentity,
        hash_alg: Option<HashAlg>,
        to_sign: Vec<u8>,
    ) -> impl Future<Output = Result<Vec<u8>, Self::Error>> + Send {
        std::future::ready(self.sign(key, hash_alg, to_sign))
    }
}

impl CredentialSigner<'_> {
    /// `to_sign` with the signature appended, as SSH carries it.
    fn sign(
        &self,
        identity: &AgentIdentity,
        hash_alg: Option<HashAlg>,
        mut to_sign: Vec<u8>,
    ) -> Result<Vec<u8>, CredentialSignError> {
        use russh::keys::signature::Signer as _;
        use russh::keys::ssh_encoding::Encode as _;
        let key = identity.public_key();
        // Keystore time is local work, not server silence.
        let _local = self.clock.local();
        let signature = match self.holding {
            KeyHolding::Held => {
                let algorithm = signature_algorithm(key.algorithm(), hash_alg);
                let raw = self
                    .credentials
                    .sign(self.key_id, algorithm.as_str(), &to_sign)?;
                held_signature(algorithm, raw)?
            }
            KeyHolding::Sealed => {
                let private = self.credentials.unseal(self.key_id)?;
                if private.public_key().key_data() != key.key_data() {
                    // Not the key offered: never sign with it.
                    return Err(CredentialSignError::Key);
                }
                private
                    .try_sign(&to_sign)
                    .map_err(|_| CredentialSignError::Key)?
            }
        };
        let encoding = |_| CredentialSignError::Key;
        let mut blob = Vec::new();
        signature.encode(&mut blob).map_err(encoding)?;
        blob.encode(&mut to_sign).map_err(encoding)?;
        Ok(to_sign)
    }
}

/// The SSH signature algorithm for `algorithm`: an RSA key signs with the
/// server's best hash.
pub(super) fn signature_algorithm(
    algorithm: ssh_key::Algorithm,
    hash_alg: Option<HashAlg>,
) -> ssh_key::Algorithm {
    match algorithm {
        ssh_key::Algorithm::Rsa { .. } => ssh_key::Algorithm::Rsa { hash: hash_alg },
        other => other,
    }
}

/// An SSH signature from the raw bytes a keystore gives for `algorithm`:
/// Ed25519's 64 bytes, RSA's PKCS#1 v1.5 signature, or ECDSA's DER
/// `SEQUENCE { r, s }`.
pub(super) fn held_signature(
    algorithm: ssh_key::Algorithm,
    raw: Vec<u8>,
) -> Result<ssh_key::Signature, CredentialSignError> {
    match algorithm {
        ssh_key::Algorithm::Ed25519 | ssh_key::Algorithm::Rsa { hash: Some(_) } => {
            Ok(ssh_key::Signature::new(algorithm, raw)?)
        }
        ssh_key::Algorithm::Ecdsa { .. } => {
            let blob = ecdsa_blob(&raw).ok_or(CredentialSignError::Key)?;
            Ok(ssh_key::Signature::new(algorithm, blob)?)
        }
        // SHA-1 RSA is never asked for, and no other key is held.
        _ => Err(CredentialSignError::Key),
    }
}

/// SSH's ECDSA signature blob, `mpint r || mpint s`, from the DER
/// `SEQUENCE { INTEGER r, INTEGER s }` a keystore gives.
pub(super) fn ecdsa_blob(der: &[u8]) -> Option<Vec<u8>> {
    use russh::keys::ssh_encoding::Encode as _;
    let (sequence, rest) = der_element(der, 0x30)?;
    let (r, after_r) = der_element(sequence, 0x02)?;
    let (s, after_s) = der_element(after_r, 0x02)?;
    if !rest.is_empty() || !after_s.is_empty() {
        return None;
    }
    let mut blob = Vec::new();
    for value in [r, s] {
        ssh_key::Mpint::from_bytes(value)
            .ok()?
            .encode(&mut blob)
            .ok()?;
    }
    Some(blob)
}
