//! The authentication chain and its russh driver.

mod signing;

#[cfg(test)]
mod signing_tests;

use std::ffi::OsStr;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use russh::client::{AuthResult, Handle};
use russh::keys::HashAlg;
use russh::keys::agent::AgentIdentity;
use russh::keys::agent::client::AgentClient;
use tokio::sync::watch;

use super::handler::{AuthBanners, ClientHandler, SessionEnd};
use super::handshake::{HandshakeClock, LocalSigner};
use crate::transport::{
    AuthMethod, CredentialError, CredentialKey, Credentials, DEVICE_KEY_ID, KeyHolding, Password,
    TransportError,
};
use signing::CredentialSigner;

/// One link of the auth chain (`docs/security/host-keys-and-auth.md`,
/// "Authentication chain").
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) enum PlannedMethod {
    None,
    Agent,
    /// The host's own imported key: its id in the credentials.
    Key(String),
    /// The app's device key, which the credentials hold as [`DEVICE_KEY_ID`].
    DeviceKey,
    /// The saved password's id.
    Password(String),
}

/// Resolves the SSH agent socket path from a host's optional `identity_agent` setting and
/// `SSH_AUTH_SOCK`. `"none"` disables agent auth; `"SSH_AUTH_SOCK"` or unset falls back to the
/// environment socket.
pub(super) fn resolve_agent_socket(
    identity_agent: Option<&str>,
    env_sock: Option<&OsStr>,
) -> Option<PathBuf> {
    let from_env = || env_sock.filter(|s| !s.is_empty()).map(PathBuf::from);
    let Some(raw) = identity_agent.map(str::trim).filter(|s| !s.is_empty()) else {
        return from_env();
    };
    if raw.eq_ignore_ascii_case("none") {
        return None;
    }
    if raw.eq_ignore_ascii_case("SSH_AUTH_SOCK") {
        return from_env();
    }
    Some(PathBuf::from(raw))
}

/// The pure plan: `none` always first (Tailscale SSH authorizes by
/// tailnet identity); agent only when `SSH_AUTH_SOCK` is set; the host's
/// imported key only when configured. No implicit `~/.ssh/id_*`
/// scanning: offering keys implicitly leaks them to any server that asks
/// (`docs/security/host-keys-and-auth.md`, "Authentication chain").
/// The app's device key requires the host's setting that allows it, and
/// comes after the host's own key. A saved password is always the last
/// resort: the chain fetches it only when every earlier method fails,
/// so on a host where the device key signs in, the password is never
/// fetched or sent.
pub(super) fn planned_methods(
    allow_device_key: bool,
    agent_sock: Option<&OsStr>,
    key_id: Option<&str>,
    device_key: bool,
    password_id: Option<&str>,
) -> Vec<PlannedMethod> {
    let mut methods = vec![PlannedMethod::None];
    if agent_sock.is_some_and(|s| !s.is_empty()) {
        methods.push(PlannedMethod::Agent);
    }
    // The device key has its own step, which the host's permission gates.
    if let Some(id) = key_id.filter(|id| *id != DEVICE_KEY_ID) {
        methods.push(PlannedMethod::Key(id.to_string()));
    }
    if device_key && allow_device_key {
        methods.push(PlannedMethod::DeviceKey);
    }
    if let Some(id) = password_id {
        methods.push(PlannedMethod::Password(id.to_string()));
    }
    methods
}

/// The effectful side of the auth chain, seamed so ordering is
/// unit-testable without a server.
#[async_trait]
pub(super) trait AuthDriver {
    /// One attempt; returns success. Rejection is a normal `false`,
    /// never an error: the chain decides what happens next.
    async fn try_none(&mut self) -> bool;
    /// Returns (success, public-key identities offered).
    async fn try_agent(&mut self) -> (bool, usize);
    /// The public half of the key the credentials hold as `key_id`; nothing
    /// secret.
    fn key(&mut self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError>;
    /// Offer `key`, signing with the credentials only once the server
    /// accepts it. A signature that can't be made fails the attempt.
    async fn try_key(&mut self, key_id: &str, key: &CredentialKey) -> bool;
    /// The saved password for `id`, fetched only when the chain reaches it.
    fn password(&mut self, id: &str) -> Result<Option<Password>, CredentialError>;
    /// Password auth; the secret never leaves this call.
    async fn try_password(&mut self, password: &Password) -> bool;
}

/// Walk the chain in order, short-circuiting on the first success. On
/// exhaustion: a check-mode URL in any server banner becomes
/// [`TransportError::CheckReauth`], otherwise the typed
/// [`TransportError::AuthFailed`] lists exactly what was tried
/// (`docs/security/host-keys-and-auth.md`, "Authentication chain").
///
/// A method can also fail because the session ended under it, and then
/// nothing more is tried. A connection lost without the server's DISCONNECT
/// is [`TransportError::ConnectionDead`], which retries, not a refusal
/// at all, even over a check-mode sign-in link: the retry prompts again.
/// A server that disconnects mid-chain ended authentication itself, so that
/// stays [`TransportError::AuthFailed`]. A server that closes without
/// DISCONNECT after accepting a key (sshd's PAM account check calls `fatal`)
/// looks the same as a killed connection, so it retries too.
///
/// A saved password that can't be read ends the chain with
/// [`TransportError::CredentialUnavailable`]; one that isn't saved is
/// skipped, untried.
pub(super) async fn run_auth_chain(
    driver: &mut (dyn AuthDriver + Send),
    methods: &[PlannedMethod],
    banners: &AuthBanners,
) -> Result<(), TransportError> {
    let mut tried = Vec::new();
    for method in methods {
        match banners.session_end() {
            Some(SessionEnd::Lost) => return Err(TransportError::ConnectionDead),
            Some(SessionEnd::ByServer) => break,
            None => {}
        }
        match method {
            PlannedMethod::None => {
                tried.push(AuthMethod::None);
                if driver.try_none().await {
                    return Ok(());
                }
            }
            PlannedMethod::Agent => {
                let (ok, identities) = driver.try_agent().await;
                tried.push(AuthMethod::Agent { identities });
                if ok {
                    return Ok(());
                }
            }
            PlannedMethod::Key(id) => {
                // The host's own key: one that's gone or can't be read now
                // ends the chain, as a password does; one never imported is
                // skipped, untried.
                let key =
                    driver
                        .key(id)
                        .map_err(|error| TransportError::CredentialUnavailable {
                            method: AuthMethod::Key,
                            error,
                        })?;
                if let Some(key) = key {
                    tried.push(AuthMethod::Key);
                    if driver.try_key(id, &key).await {
                        return Ok(());
                    }
                }
            }
            PlannedMethod::DeviceKey => {
                // A device key that's missing or can't be read is skipped,
                // untried: the host's password still signs in.
                if let Ok(Some(key)) = driver.key(DEVICE_KEY_ID) {
                    tried.push(AuthMethod::DeviceKey);
                    if driver.try_key(DEVICE_KEY_ID, &key).await {
                        return Ok(());
                    }
                }
            }
            PlannedMethod::Password(id) => {
                let password =
                    driver
                        .password(id)
                        .map_err(|error| TransportError::CredentialUnavailable {
                            method: AuthMethod::Password,
                            error,
                        })?;
                if let Some(password) = password {
                    tried.push(AuthMethod::Password);
                    if driver.try_password(&password).await {
                        return Ok(());
                    }
                }
            }
        }
    }
    if banners.session_end() == Some(SessionEnd::Lost) {
        return Err(TransportError::ConnectionDead);
    }
    if let Some(url) = banners.sign_in() {
        return Err(TransportError::CheckReauth { url });
    }
    Err(TransportError::AuthFailed {
        methods_tried: tried,
        banner: banners.last(),
    })
}

/// How long a failed attempt on a closed session waits for its handler.
const SESSION_END_SETTLE: Duration = Duration::from_secs(2);

/// The auth chain over a live russh session.
pub(super) struct RusshAuthDriver<'a> {
    pub(super) handle: &'a mut Handle<ClientHandler>,
    pub(super) user: &'a str,
    /// Set when the handler drops, after it has recorded how the session ended.
    pub(super) closed: watch::Receiver<bool>,
    /// The connect's silence clock: agent work is local, not server silence.
    pub(super) clock: Arc<HandshakeClock>,
    pub(super) credentials: Option<&'a dyn Credentials>,
    /// Explicit Unix socket path for `IdentityAgent` (or `SSH_AUTH_SOCK`).
    pub(super) agent_sock: Option<PathBuf>,
}

impl RusshAuthDriver<'_> {
    /// A failed attempt on a closed session may have started just before
    /// russh called `disconnected`: wait (bounded) for the handler to record
    /// the session's end, so the chain reads it.
    async fn settle(&mut self, ok: bool) -> bool {
        if !ok && self.handle.is_closed() {
            let _ =
                tokio::time::timeout(SESSION_END_SETTLE, self.closed.wait_for(|closed| *closed))
                    .await;
        }
        ok
    }

    /// Modern sshd rejects SHA-1 `ssh-rsa`; RSA keys get the server's
    /// best advertised hash, everything else uses its native algorithm.
    /// The hash an RSA key signs with: the server's best, or SHA-512 when it
    /// doesn't say. Never SHA-1, which keystores don't sign with either.
    async fn rsa_hash(&mut self, algorithm: russh::keys::Algorithm) -> Option<HashAlg> {
        if !algorithm.is_rsa() {
            return None;
        }
        match self.handle.best_supported_rsa_hash().await {
            Ok(Some(Some(hash))) => Some(hash),
            _ => Some(HashAlg::Sha512),
        }
    }
}

#[async_trait]
impl AuthDriver for RusshAuthDriver<'_> {
    async fn try_none(&mut self) -> bool {
        self.clock.requesting();
        let ok = matches!(
            self.handle.authenticate_none(self.user).await,
            Ok(AuthResult::Success)
        );
        self.settle(ok).await
    }

    async fn try_agent(&mut self) -> (bool, usize) {
        self.clock.requesting();
        let local = self.clock.local();
        let Ok(mut agent) = connect_agent(self.agent_sock.as_deref()).await else {
            return (false, 0);
        };
        let identities = agent.request_identities().await.unwrap_or_default();
        drop(local);
        let mut agent = LocalSigner {
            inner: &mut agent,
            clock: Arc::clone(&self.clock),
        };
        let offered = identities.len();
        for identity in identities {
            let ok = match identity {
                AgentIdentity::PublicKey { key, .. } => {
                    let hash = self.rsa_hash(key.algorithm()).await;
                    matches!(
                        self.handle
                            .authenticate_publickey_with(self.user, key, hash, &mut agent)
                            .await,
                        Ok(AuthResult::Success)
                    )
                }
                // OpenSSH user certificates are ordinary agent
                // identities: the "Authentication chain" section of
                // `docs/security/host-keys-and-auth.md` offers agent
                // identities without excluding them. Its CA exclusion
                // (under "Desktop: other hosts") is about server HOST keys,
                // not user auth.
                AgentIdentity::Certificate { certificate, .. } => matches!(
                    self.handle
                        .authenticate_certificate_with(self.user, certificate, None, &mut agent)
                        .await,
                    Ok(AuthResult::Success)
                ),
            };
            if ok {
                return (true, offered);
            }
            if self.handle.is_closed() {
                break;
            }
        }
        (self.settle(false).await, offered)
    }

    fn key(&mut self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError> {
        let _local = self.clock.local();
        self.credentials
            .map_or(Ok(None), |credentials| credentials.key(key_id))
    }

    async fn try_key(&mut self, key_id: &str, key: &CredentialKey) -> bool {
        self.clock.requesting();
        let Some(credentials) = self.credentials else {
            return false;
        };
        let algorithm = key.public_key.algorithm();
        // RUSTSEC-2023-0071: an RSA private key never signs in-process.
        if key.holding == KeyHolding::Sealed && !local_signing_algorithm_allowed(algorithm.clone())
        {
            return false;
        }
        let hash = self.rsa_hash(algorithm).await;
        let mut signer = CredentialSigner {
            credentials,
            key_id,
            holding: key.holding,
            clock: Arc::clone(&self.clock),
        };
        // A signature that can't be made abandons the attempt (russh 0.65),
        // so the chain moves on to the next method.
        let ok = matches!(
            self.handle
                .authenticate_publickey_with(self.user, key.public_key.clone(), hash, &mut signer)
                .await,
            Ok(AuthResult::Success)
        );
        self.settle(ok).await
    }

    fn password(&mut self, id: &str) -> Result<Option<Password>, CredentialError> {
        let Some(credentials) = self.credentials else {
            return Ok(None);
        };
        let _local = self.clock.local();
        credentials.password(id)
    }

    async fn try_password(&mut self, password: &Password) -> bool {
        self.clock.requesting();
        let ok = matches!(
            self.handle
                .authenticate_password(self.user, password.secret())
                .await,
            Ok(AuthResult::Success)
        );
        self.settle(ok).await
    }
}

#[cfg(unix)]
async fn connect_agent(
    socket: Option<&std::path::Path>,
) -> Result<AgentClient<tokio::net::UnixStream>, russh::keys::Error> {
    if let Some(path) = socket {
        AgentClient::connect_uds(path).await
    } else {
        AgentClient::connect_env().await
    }
}

#[cfg(not(unix))]
async fn connect_agent(
    _socket: Option<&std::path::Path>,
) -> Result<AgentClient<tokio::io::DuplexStream>, russh::keys::Error> {
    AgentClient::connect_env().await
}

pub(super) fn local_signing_algorithm_allowed(algorithm: russh::keys::Algorithm) -> bool {
    !algorithm.is_rsa()
}
