//! Host-key verification: the security boundary, decided once.
//!
//! Three policies (`docs/security/host-keys-and-auth.md`):
//! - `TailnetVerifier` (with `desktop-tools`) pins against the host keys Tailscale
//!   distributes in `tailscale status --json` (`sshHostKeys`).
//! - [`KnownHostsVerifier`]: OpenSSH `known_hosts` semantics for
//!   non-tailnet hosts.
//! - Android TOFU + app-pinned store: implemented by [`HostPinStore`]
//!   behind the FFI boundary; the store file is `known_hosts` format,
//!   so the matching logic here is the reference implementation.
//!
//! The verifiers are consumed by RusshTransport
//! (`check_server_key`). The OpenSSH transport path never calls them:
//! there the `ssh` binary enforces `known_hosts` itself, and
//! `BatchMode=yes` makes an unknown host fail closed instead of
//! prompting.
//!
//! Hard rules, for every policy (`docs/security/host-keys-and-auth.md`,
//! "Rules for every policy"):
//! - [`VerifyOutcome::Mismatch`] and [`VerifyOutcome::Revoked`] are
//!   terminal. No UI may offer to continue past them; recovery is an
//!   explicit out-of-band pin reset.
//! - [`VerifyOutcome::Unknown`] is promptable only under the Android
//!   and macOS TOFU policies. Non-interactive callers surface it as a
//!   typed error with a remediation hint.

mod known_hosts;
mod pin_store;
#[cfg(feature = "desktop-tools")]
mod tailnet;

pub use known_hosts::KnownHostsVerifier;
pub use pin_store::{HostPin, HostPinStore, PinStoreError};
#[cfg(feature = "desktop-tools")]
pub use tailnet::{TailnetVerifier, resolve_tailscale_binary};

use ssh_key::{HashAlg, PublicKey};

/// A server host key, independent of transport library.
///
/// Wraps `ssh_key::PublicKey` (the same crate russh hands to
/// `check_server_key`, so RusshTransport's wiring is a plain `From`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HostKey {
    key: PublicKey,
}

impl HostKey {
    /// Parse from an OpenSSH one-line public key: `<alg> <base64>
    /// [comment]` (the format in `sshHostKeys`, `known_hosts` key
    /// fields, and `ssh-keyscan` output minus the host column).
    pub fn from_openssh(line: &str) -> Result<Self, HostKeyError> {
        let key = PublicKey::from_openssh(line.trim())
            .map_err(|e| HostKeyError::Parse(format!("bad public key: {e}")))?;
        Ok(Self { key })
    }

    /// Algorithm identifier as OpenSSH spells it (`ssh-ed25519`, …).
    pub fn algorithm(&self) -> String {
        self.key.algorithm().to_string()
    }

    /// OpenSSH-presentation SHA-256 fingerprint:
    /// `SHA256:<unpadded base64>`, byte-identical to `ssh-keygen -lf`.
    pub fn fingerprint_sha256(&self) -> String {
        self.key.fingerprint(HashAlg::Sha256).to_string()
    }

    /// Canonical OpenSSH public-key fields (`<algorithm> <base64>`).
    pub fn to_openssh(&self) -> Result<String, HostKeyError> {
        self.key
            .to_openssh()
            .map_err(|e| HostKeyError::Parse(format!("cannot encode public key: {e}")))
    }

    /// Key-material equality: algorithm + blob, comments ignored.
    pub fn matches(&self, other: &PublicKey) -> bool {
        self.key.key_data() == other.key_data()
    }

    pub(crate) fn as_public_key(&self) -> &PublicKey {
        &self.key
    }
}

impl From<PublicKey> for HostKey {
    fn from(key: PublicKey) -> Self {
        Self { key }
    }
}

/// Data the Android TOFU first-contact prompt must show
/// (`docs/security/host-keys-and-auth.md`, "First-contact prompt").
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FirstContact {
    pub host: String,
    pub port: u16,
    pub algorithm: String,
    pub fingerprint_sha256: String,
    /// Canonical OpenSSH public-key fields. This is deliberately carried with
    /// the verifier result so a TOFU store can bind the accepted bytes to the
    /// exact fingerprint the user saw instead of re-fetching or parsing UI
    /// text.
    pub public_key_openssh: String,
    /// Key algorithms already pinned for this host under *other*
    /// algorithms. Empty on a true first contact; non-empty means the
    /// host is known but is presenting a key type with no pin, so the
    /// prompt must carry a stronger warning
    /// (`docs/security/host-keys-and-auth.md`, "First-contact prompt").
    pub known_other_algorithms: Vec<String>,
}

/// Which trust source produced a terminal [`VerifyOutcome::Mismatch`] or
/// [`VerifyOutcome::Revoked`] verdict, so desktop UIs can guide out-of-band remediation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrustSource {
    /// Tailscale control-plane distributed `sshHostKeys`.
    Tailnet,
    /// User-managed OpenSSH `known_hosts` file (read-only to TNTmux).
    KnownHosts,
    /// TNTmux's writable TOFU pin store (`host_pins`).
    AppPinStore,
}

/// Result of verifying one presented host key against one policy.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum VerifyOutcome {
    /// Key matches a pin. Proceed.
    Trusted,
    /// No pin for this host (or none for this algorithm). Promptable
    /// under TOFU only; a typed error on non-TOFU callers.
    Unknown { first_contact: FirstContact },
    /// A pin exists for this host+algorithm and the presented key
    /// differs. Terminal: never promptable.
    Mismatch {
        /// Fingerprints of the pinned keys that disagree.
        expected: Vec<String>,
        /// Fingerprint of the key the server presented.
        got: String,
        /// Which trust source held the disagreeing pin.
        source: TrustSource,
    },
    /// The presented key is explicitly revoked (`@revoked`). Terminal.
    Revoked {
        /// Which trust source held the `@revoked` entry.
        source: TrustSource,
    },
}

/// Verifier failure: could not *evaluate* the policy (missing
/// tailscale binary, unreadable status JSON, I/O error on
/// `known_hosts`). Never conflate with a verification verdict: an
/// error fails the connection closed.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HostKeyError {
    /// The trust source could not be read or understood.
    Source(String),
    /// A presented key could not be parsed.
    Parse(String),
}

impl std::fmt::Display for HostKeyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            HostKeyError::Source(m) => write!(f, "host key trust source: {m}"),
            HostKeyError::Parse(m) => write!(f, "host key parse: {m}"),
        }
    }
}

impl std::error::Error for HostKeyError {}

/// One host-key policy. Synchronous by design: implementations read
/// local files or run the `tailscale` command. RusshTransport calls
/// this from async context via `spawn_blocking`; implementations must
/// be `Send + Sync` and cheap enough to run per connection attempt.
pub trait HostKeyVerifier: Send + Sync {
    fn verify(&self, host: &str, port: u16, key: &HostKey) -> Result<VerifyOutcome, HostKeyError>;
}

/// The desktop composition: ask `first` (tailnet pins); only `Unknown`
/// falls through to `fallback` (known_hosts). This *is* the documented
/// semantics (`docs/security/host-keys-and-auth.md`,
/// "Desktop: tailnet hosts"): a sidecar sshd on a non-22 port or a peer
/// without `sshHostKeys` is not vouched for by the control plane and uses
/// the `known_hosts` rules ("Desktop: other hosts").
/// Terminal verdicts (`Trusted`/`Mismatch`/`Revoked`) never fall
/// through, and verifier *errors* never fall through either (fail
/// closed, as "Rules for every policy" requires).
#[cfg(feature = "desktop-tools")]
pub struct ChainVerifier {
    first: Box<dyn HostKeyVerifier>,
    fallback: Box<dyn HostKeyVerifier>,
}

#[cfg(feature = "desktop-tools")]
impl ChainVerifier {
    pub fn new(
        first: impl HostKeyVerifier + 'static,
        fallback: impl HostKeyVerifier + 'static,
    ) -> Self {
        Self {
            first: Box::new(first),
            fallback: Box::new(fallback),
        }
    }
}

#[cfg(feature = "desktop-tools")]
impl HostKeyVerifier for ChainVerifier {
    fn verify(&self, host: &str, port: u16, key: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        match self.first.verify(host, port, key)? {
            VerifyOutcome::Unknown { .. } => self.fallback.verify(host, port, key),
            outcome => Ok(outcome),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // A fixed ed25519 key pair's public half (generated once with
    // ssh-keygen for deterministic unit tests; integration tests
    // generate fresh keys and diff against `ssh-keygen -lf`).
    pub(crate) const ED25519_A: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIB3faJVLBInJmVX5wFSJDVwCPdb0h5rq/hUZKPvOu5DK test-a";

    #[test]
    fn parse_and_algorithm() {
        let k = HostKey::from_openssh(ED25519_A).unwrap();
        assert_eq!(k.algorithm(), "ssh-ed25519");
        assert!(k.fingerprint_sha256().starts_with("SHA256:"));
    }

    #[test]
    fn comment_does_not_affect_equality_or_fingerprint() {
        let a = HostKey::from_openssh(ED25519_A).unwrap();
        let b = HostKey::from_openssh(&ED25519_A.replace(" test-a", " renamed")).unwrap();
        assert_eq!(a.fingerprint_sha256(), b.fingerprint_sha256());
        assert!(a.matches(b.as_public_key()));
    }

    #[test]
    fn garbage_is_a_typed_parse_error_not_a_panic() {
        for bad in [
            "",
            "ssh-ed25519",
            "ssh-ed25519 not-base64!!",
            "ssh-ed25519 AAAA",
            &"x".repeat(64 * 1024),
        ] {
            match HostKey::from_openssh(bad) {
                Err(HostKeyError::Parse(_)) => {}
                other => panic!("expected Parse error for {bad:.40?}, got {other:?}"),
            }
        }
    }

    #[cfg(feature = "desktop-tools")]
    mod chain {
        use super::*;

        struct Stub(Result<VerifyOutcome, HostKeyError>);
        impl HostKeyVerifier for Stub {
            fn verify(
                &self,
                _host: &str,
                _port: u16,
                _key: &HostKey,
            ) -> Result<VerifyOutcome, HostKeyError> {
                self.0.clone()
            }
        }

        fn unknown() -> VerifyOutcome {
            VerifyOutcome::Unknown {
                first_contact: FirstContact {
                    host: "h".into(),
                    port: 22,
                    algorithm: "ssh-ed25519".into(),
                    fingerprint_sha256: "SHA256:x".into(),
                    public_key_openssh: ED25519_A.into(),
                    known_other_algorithms: Vec::new(),
                },
            }
        }

        fn key() -> HostKey {
            HostKey::from_openssh(ED25519_A).unwrap()
        }

        #[test]
        fn unknown_falls_through_to_fallback() {
            let v = ChainVerifier::new(Stub(Ok(unknown())), Stub(Ok(VerifyOutcome::Trusted)));
            assert_eq!(v.verify("h", 22, &key()).unwrap(), VerifyOutcome::Trusted);
            // Fallback's Unknown is the verdict (nothing further to try).
            let v = ChainVerifier::new(Stub(Ok(unknown())), Stub(Ok(unknown())));
            assert!(matches!(
                v.verify("h", 22, &key()).unwrap(),
                VerifyOutcome::Unknown { .. }
            ));
        }

        #[test]
        fn terminal_verdicts_never_fall_through() {
            for verdict in [
                VerifyOutcome::Trusted,
                VerifyOutcome::Mismatch {
                    expected: vec!["SHA256:a".into()],
                    got: "SHA256:b".into(),
                    source: TrustSource::Tailnet,
                },
                VerifyOutcome::Revoked {
                    source: TrustSource::KnownHosts,
                },
            ] {
                // The fallback would trust, so it must never be consulted.
                let v =
                    ChainVerifier::new(Stub(Ok(verdict.clone())), Stub(Ok(VerifyOutcome::Trusted)));
                assert_eq!(v.verify("h", 22, &key()).unwrap(), verdict);
            }
        }

        #[test]
        fn errors_fail_closed_never_fall_through() {
            let v = ChainVerifier::new(
                Stub(Err(HostKeyError::Source("no tailscale binary".into()))),
                Stub(Ok(VerifyOutcome::Trusted)),
            );
            assert!(matches!(
                v.verify("h", 22, &key()),
                Err(HostKeyError::Source(_))
            ));
            // Fallback errors propagate too.
            let v = ChainVerifier::new(
                Stub(Ok(unknown())),
                Stub(Err(HostKeyError::Source("unreadable".into()))),
            );
            assert!(matches!(
                v.verify("h", 22, &key()),
                Err(HostKeyError::Source(_))
            ));
        }
    }
}
