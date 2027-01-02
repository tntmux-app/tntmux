//! `RusshTransport`: pure-Rust in-process SSH transport (ARCHITECTURE.md,
//! "Transport"), which Android requires.
//!
//! One `Connection` = one russh session; channels are cheap and
//! multiplexed over the session handle. No pty anywhere: TNTmux uses
//! plain exec + control mode only. Host-key verification and the auth
//! chain follow `docs/security/host-keys-and-auth.md`: the chain
//! is `none` → agent → the host's imported key → device key → password →
//! typed `AuthFailed`. Device keys require per-host permission and an app path;
//! passwords require a saved password, fetched from the `Credentials` only
//! when the chain reaches it. A `+password` username (Tailscale check mode)
//! is passed through verbatim.
//!
//! Deliberately **eager** `connect()` (unlike `OpenSshTransport`'s lazy
//! ControlMaster handle): TCP, KEX (host-key check), and auth all happen
//! before the handle is returned, so failures surface typed at connect
//! time. After TCP connects, a server silent past `EXCHANGE_SILENCE` during
//! key exchange fails the connect. Authentication and sign-in allow longer
//! silences.
//!
//! While the connection has active demand, it sends a ping after
//! `KEEPALIVE_INTERVAL` of quiet. If no reply arrives within
//! `KEEPALIVE_TIMEOUT`, every connection method returns
//! [`TransportError::ConnectionDead`]. The caller reconnects by opening a new
//! connection. The interval plus the reply timeout bounds detection at 45 s.
//! All channels share one russh session loop, so a stream consumer that stops
//! draining can block ping replies. The pump kills the stalled stream after
//! `STREAM_STALL_TIMEOUT`. Even with this delay, detection takes at most
//! 10 + 45 = 55 s, under the 60 s bound.
//!
//! Fully hidden connections park without client probes
//! or timers; renewed demand checks immediately. A NAT or server can
//! still expire an idle socket, which resume detects before reconnect.

mod auth;
mod channel;
mod handler;
mod handshake;
mod heartbeat;

#[cfg(test)]
mod auth_tests;
#[cfg(test)]
mod channel_tests;
#[cfg(test)]
mod config_tests;
#[cfg(test)]
mod credential_wire_tests;
#[cfg(test)]
mod fixtures_tests;
#[cfg(test)]
mod handler_tests;
#[cfg(test)]
mod handshake_tests;
#[cfg(test)]
mod heartbeat_tests;
#[cfg(test)]
mod sign_in_tests;
#[cfg(test)]
mod socket_tests;

pub use handler::SignInPrompts;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use tokio::sync::watch;
use tokio::task::JoinSet;

use crate::energy::EnergyStats;
use crate::hostkey::HostKeyVerifier;
use crate::transport::{
    Connection, Credentials, Host, Transport, TransportError, unreachable_from_io,
};
use auth::{RusshAuthDriver, planned_methods, resolve_agent_socket, run_auth_chain};
use channel::RusshConnection;
use handler::{AuthBanners, ClientHandler, SignInWait};
use handshake::{
    CountingStream, HandshakeClock, SILENCE, SilenceBounds, connect_socket, handshake_silent,
    server_silent,
};
use heartbeat::{ActivityDemand, heartbeat};

/// Pure-Rust SSH transport. Cloning the verifier in is cheap; one
/// transport serves any number of hosts (one session per `connect`).
pub struct RusshTransport {
    verifier: Arc<dyn HostKeyVerifier>,
    /// Saved secrets, fetched when the auth chain reaches the method that needs one:
    /// saved passwords, the host's own imported key, and the app's device key
    /// (offered, with the host's permission, after the host's own key and before any
    /// password).
    credentials: Option<Arc<dyn Credentials>>,
    energy: Arc<EnergyStats>,
    sign_in: Option<Arc<dyn SignInPrompts>>,
    /// [`SILENCE`]; shorter in tests.
    silence: SilenceBounds,
}

impl RusshTransport {
    /// `verifier` decides every server host key
    /// (`docs/security/host-keys-and-auth.md`, "Rules for every policy":
    /// `Mismatch` and `Revoked` are terminal, verifier errors fail closed,
    /// `Unknown` is a typed error here and promptable only under Android TOFU).
    pub fn new(verifier: Arc<dyn HostKeyVerifier>) -> Self {
        Self {
            verifier,
            credentials: None,
            energy: EnergyStats::new(),
            sign_in: None,
            silence: SILENCE,
        }
    }

    /// Fetch saved passwords and the device key from `credentials` when a host's chain
    /// reaches them. The device key is tried before the host's saved password
    /// (`docs/security/host-keys-and-auth.md`, "Authentication chain"), so installing it
    /// on a host retires the password with no config change.
    pub fn with_credentials(mut self, credentials: Arc<dyn Credentials>) -> Self {
        self.credentials = Some(credentials);
        self
    }

    /// Report Tailscale check-mode sign-in links while a connect waits.
    pub fn with_sign_in_prompts(mut self, prompts: Arc<dyn SignInPrompts>) -> Self {
        self.sign_in = Some(prompts);
        self
    }

    /// Record wire, probe and connection-end counters into `energy`.
    pub fn with_energy(mut self, energy: Arc<EnergyStats>) -> Self {
        self.energy = energy;
        self
    }

    pub fn energy(&self) -> &Arc<EnergyStats> {
        &self.energy
    }
}

#[async_trait]
impl Transport for RusshTransport {
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        let port = host.port.unwrap_or(22);
        let user = resolve_user(host)?;
        let banners = Arc::new(AuthBanners::new(
            self.sign_in.clone(),
            (host.name.clone(), port, user.clone()),
        ));
        // Ends a reported sign-in wait however this connect finishes,
        // including when the caller drops it.
        let _sign_in = SignInWait(&banners);
        let (closed, _) = watch::channel(false);
        let stats = self.energy.connection(host);
        let activity = Arc::new(ActivityDemand::with_stats(Arc::clone(&stats)));
        let config = Arc::new(client_config());
        // TCP (and DNS) stay OS-bound: MagicDNS family fallback can stall.
        let (socket, shutdown) = connect_socket(&host.name, port).await?;
        let clock = HandshakeClock::new();
        let handler = ClientHandler {
            host: host.name.clone(),
            port,
            verifier: Arc::clone(&self.verifier),
            banners: Arc::clone(&banners),
            closed: closed.clone(),
            activity: Arc::clone(&activity),
            clock: Arc::clone(&clock),
        };
        let socket = CountingStream {
            inner: socket,
            stats: Arc::clone(&stats),
            clock: Arc::clone(&clock),
        };
        let handshake = async {
            let mut handle = russh::client::connect_stream(config, socket, handler)
                .await
                .map_err(map_connect_error)?;
            let env_agent_sock = std::env::var_os("SSH_AUTH_SOCK");
            let agent_sock =
                resolve_agent_socket(host.identity_agent.as_deref(), env_agent_sock.as_deref());
            let methods = planned_methods(
                host.allow_device_key,
                agent_sock.as_deref().map(std::path::Path::as_os_str),
                host.key_id.as_deref(),
                self.credentials.is_some(),
                host.password_id.as_deref(),
            );
            let mut driver = RusshAuthDriver {
                handle: &mut handle,
                user: &user,
                closed: closed.subscribe(),
                clock: Arc::clone(&clock),
                credentials: self.credentials.as_deref(),
                agent_sock,
            };
            run_auth_chain(&mut driver, &methods, &banners).await?;
            Ok::<_, TransportError>(handle)
        };
        let handle = tokio::select! {
            biased;
            handle = handshake => handle?,
            stalled = server_silent(&clock, self.silence, &shutdown) => {
                // russh's session task may be parked on a read that nothing
                // ever completes; the shutdown ends it.
                shutdown.close();
                return Err(handshake_silent(stalled, banners.last()));
            }
        };
        let handle = Arc::new(handle);
        stats.established();
        activity.received();
        let heartbeat_handle = Arc::clone(&handle);
        let heartbeat_closed = closed.clone();
        let heartbeat_activity = Arc::clone(&activity);
        let heartbeat_socket = Arc::clone(&shutdown);
        #[expect(
            clippy::disallowed_methods,
            reason = "the session owns its heartbeat: it keeps the worker's handle and aborts it when dropped"
        )]
        let worker = tokio::spawn(async move {
            let failed = heartbeat(
                || async {
                    // russh 0.67.1 ignores cancellation of its ping reply
                    // oneshot. A successful return alone is not liveness.
                    heartbeat_handle.send_ping().await.is_ok() && !heartbeat_handle.is_closed()
                },
                heartbeat_activity,
                heartbeat_closed.subscribe(),
            )
            .await;
            // Do not queue disconnect behind a blocked session writer.
            // Shutdown wakes even a russh task stalled in socket flush.
            heartbeat_socket.close();
            if failed {
                heartbeat_closed.send_replace(true);
            }
        });
        Ok(Arc::new(RusshConnection {
            handle,
            activity,
            closed,
            worker,
            shutdown,
            pumps: Mutex::new(JoinSet::new()),
        }))
    }
}

/// The login user: explicit `Host.user` wins (a Tailscale check-mode
/// `+password` suffix passes through verbatim: never synthesized,
/// never parsed; `docs/security/host-keys-and-auth.md`,
/// "Tailscale check mode"); otherwise the local user, like OpenSSH.
fn resolve_user(host: &Host) -> Result<String, TransportError> {
    if let Some(user) = &host.user {
        return Ok(user.clone());
    }
    std::env::var("USER")
        .or_else(|_| std::env::var("LOGNAME"))
        .map_err(|_| TransportError::NoUser)
}

/// Compression offered in order (see [`client_config`]).
const PREFERRED_COMPRESSION: &[russh::compression::Name] = &[
    russh::compression::ZLIB_LEGACY,
    russh::compression::ZLIB,
    russh::compression::NONE,
];

/// The client `Config` for every connection.
///
/// `nodelay`: keystroke-latency parity for control mode, since OpenSSH
/// sets `TCP_NODELAY`. No TCP connect timeout: MagicDNS A+AAAA can stall
/// the IPv6→IPv4 fallback (ARCHITECTURE.md, "Timeouts"), so an
/// unanswered SYN stays OS-bound. From the version exchange to the end
/// of authentication, [`handshake::EXCHANGE_SILENCE`] and its kin bound
/// a silent server; the keepalives (the heartbeat worker starts after
/// authentication) bound the rest.
///
/// `ssh-rsa` (RSA with SHA-1) is filtered from the offer list: OpenSSH
/// turned it off client-side in 8.8, and it is the only weak default in
/// russh 0.67.1's `Preferred::DEFAULT` (`Algorithm::Rsa { hash: None }`,
/// negotiation.rs). Honest RSA servers negotiate rsa-sha2-256/512, so
/// RSA host-key pins keep working: pinning is blob equality, and the
/// presented key is unchanged by the signature algorithm.
///
/// No time-based rekey: russh's default rekeys every hour of monotonic
/// (awake) time, which was a dormant connection's only overnight traffic.
/// OpenSSH's client does no timed rekey either (`RekeyLimit default
/// none`); keys still renew after 1 GiB each way, and a server-initiated
/// rekey is still answered.
///
/// Compression is offered first: return captures and streamed output are
/// escape-heavy text, so fewer radio bytes and faster returns on slow
/// links. `zlib@openssh.com` starts only after authentication, so it
/// leads; servers without compression (such as Tailscale SSH) negotiate
/// `none`. russh's default offers `none` first, which every server
/// accepts, so compression was never used.
///
/// `max_channels` keeps russh's default (`1024`), which covers TNTmux's
/// multiplexed exec and control channels while bounding server-initiated opens.
fn client_config() -> russh::client::Config {
    let mut config = russh::client::Config::default();
    config.nodelay = true;
    // Replaced by the transport's single demand-gated connection heartbeat.
    config.keepalive_interval = None;
    config.limits = russh::Limits::new(1 << 30, 1 << 30, Duration::MAX);
    config.preferred = russh::Preferred {
        // CA-based host identity is outside TNTmux's locked trust model.
        // Keep this explicit rather than inheriting an upstream default.
        host_key_certificates: std::borrow::Cow::Borrowed(&[]),
        key: russh::Preferred::DEFAULT
            .key
            .iter()
            .filter(|a| !matches!(a, russh::keys::Algorithm::Rsa { hash: None }))
            .cloned()
            .collect::<Vec<_>>()
            .into(),
        compression: std::borrow::Cow::Borrowed(PREFERRED_COMPRESSION),
        ..russh::Preferred::DEFAULT
    };
    config
}

/// Whether a key exchange negotiated compression in either direction.
fn compressed(names: &russh::Names) -> bool {
    !matches!(
        (&names.client_compression, &names.server_compression),
        (
            russh::compression::Compression::None,
            russh::compression::Compression::None
        )
    )
}

/// I/O errors and a peer disconnect during version exchange or initial KEX
/// classify into the `Unreachable` family. This runs before authentication.
fn map_connect_error(e: TransportError) -> TransportError {
    match e {
        TransportError::Backend(source) => match source.downcast::<russh::Error>() {
            Ok(source) => match *source {
                russh::Error::IO(error) => unreachable_from_io(error),
                russh::Error::Disconnect => unreachable_from_io(std::io::Error::new(
                    std::io::ErrorKind::ConnectionAborted,
                    russh::Error::Disconnect,
                )),
                _ => TransportError::Backend(source),
            },
            Err(source) => TransportError::Backend(source),
        },
        other => other,
    }
}

impl From<russh::Error> for TransportError {
    fn from(error: russh::Error) -> Self {
        TransportError::Backend(Box::new(error))
    }
}

fn russh_error(error: &TransportError) -> Option<&russh::Error> {
    match error {
        TransportError::Backend(source) => source.downcast_ref(),
        _ => None,
    }
}
