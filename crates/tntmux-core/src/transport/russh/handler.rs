//! Host key verification, sign-in banners and SSH session callbacks.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use russh::client::Session;
use russh::keys::PublicKeyOrCertificate;
use tokio::sync::watch;

use super::handshake::HandshakeClock;
use super::heartbeat::ActivityDemand;
use super::{compressed, russh_error};
use crate::energy::EndCause;
use crate::hostkey::{HostKey, HostKeyError, HostKeyVerifier, VerifyOutcome};
use crate::transport::TransportError;

/// Tailscale SSH check mode does not refuse authentication: the server
/// sends a sign-in link in an auth banner and holds the request open
/// (up to 30 minutes in tailssh) until the user signs in through a
/// browser, then the login continues. A connect reports the link as
/// soon as it arrives, and later the end of that wait, so a UI can offer
/// the link while the connection waits.
pub trait SignInPrompts: Send + Sync {
    /// Wait `wait` (unique per connect, increasing) of `user@host:port`
    /// needs the user to open `url`: an https link with a plain host name
    /// and no user info. A newer link for the same wait replaces the older.
    fn required(&self, wait: u64, host: &str, port: u16, user: &str, url: &str);
    /// Wait `wait` ended: signed in, refused, timed out, or cancelled.
    /// Called once, after its last `required`; nothing follows it.
    fn finished(&self, wait: u64);
}

static NEXT_SIGN_IN_WAIT: AtomicU64 = AtomicU64::new(1);

/// Whether a check-mode `url` from `banner` may be offered for opening:
/// the banner names Tailscale, and the link is https to a plain ASCII
/// host (no user info, escapes or backslashes that could disguise
/// where it leads).
pub(super) fn offerable_sign_in(banner: &str, url: &str) -> bool {
    let Some(rest) = url.strip_prefix("https://") else {
        return false;
    };
    let authority = rest.split(['/', '?', '#']).next().unwrap_or_default();
    banner.contains("Tailscale")
        && !authority.is_empty()
        && authority
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | ':'))
}

/// russh client handler: verifies the server host key through the
/// [`HostKeyVerifier`] and captures the auth banner (the Tailscale
/// check-mode URL surface). `Error = TransportError`, so verdict errors
/// from `check_server_key` propagate out of `connect()` unchanged;
/// returning `Ok(false)` would collapse them into an untyped
/// `russh::Error::UnknownKey` and is never used.
pub(super) struct ClientHandler {
    pub(super) host: String,
    pub(super) port: u16,
    pub(super) verifier: Arc<dyn HostKeyVerifier>,
    pub(super) banners: Arc<AuthBanners>,
    pub(super) closed: watch::Sender<bool>,
    pub(super) activity: Arc<ActivityDemand>,
    pub(super) clock: Arc<HandshakeClock>,
}

/// The server's auth banners during one connect. A check-mode sign-in
/// link is kept apart from the last banner, because a held login's
/// failure notice arrives after it, and is reported on arrival.
pub(super) struct AuthBanners {
    state: Mutex<BannerState>,
    prompts: Option<Arc<dyn SignInPrompts>>,
    pub(super) wait: u64,
    /// (host, port, user) as the prompts report them.
    target: (String, u16, String),
}

#[derive(Default)]
struct BannerState {
    last: Option<String>,
    sign_in: Option<String>,
    reported: bool,
    /// The connect returned: a late banner from the session task is no
    /// longer reported, so no link outlives its wait.
    ended: bool,
    /// How the session ended, once it has.
    session: Option<SessionEnd>,
}

/// How a session ended during its connect.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum SessionEnd {
    /// The server sent DISCONNECT: it ended authentication deliberately
    /// (too many failures, no methods left) or shut down.
    ByServer,
    /// The connection died without one (EOF, reset, a killed sshd).
    Lost,
}

impl AuthBanners {
    pub(super) fn new(
        prompts: Option<Arc<dyn SignInPrompts>>,
        target: (String, u16, String),
    ) -> Self {
        Self {
            state: Mutex::new(BannerState::default()),
            prompts,
            wait: NEXT_SIGN_IN_WAIT.fetch_add(1, Ordering::Relaxed),
            target,
        }
    }

    /// Records `banner`; true when it offers a check-mode sign-in link.
    pub(super) fn received(&self, banner: &str) -> bool {
        let Ok(mut state) = self.state.lock() else {
            return false;
        };
        state.last = Some(banner.to_string());
        let Some(url) = crate::failure::extract_reauth_url(banner) else {
            return false;
        };
        state.sign_in = Some(url.clone());
        if let Some(prompts) = &self.prompts
            && !state.ended
            && offerable_sign_in(banner, &url)
        {
            // Under the lock, so `finished` can never overtake it.
            state.reported = true;
            let (host, port, user) = &self.target;
            prompts.required(self.wait, host, *port, user, &url);
        }
        true
    }

    /// Reports the end of a reported wait, once; later banners are ignored.
    pub(super) fn end(&self) {
        let Ok(mut state) = self.state.lock() else {
            return;
        };
        state.ended = true;
        if std::mem::take(&mut state.reported)
            && let Some(prompts) = &self.prompts
        {
            prompts.finished(self.wait);
        }
    }

    pub(super) fn last(&self) -> Option<String> {
        self.state.lock().ok().and_then(|state| state.last.clone())
    }

    pub(super) fn sign_in(&self) -> Option<String> {
        self.state
            .lock()
            .ok()
            .and_then(|state| state.sign_in.clone())
    }

    /// Records how the session ended; the first record wins.
    pub(super) fn session_ended(&self, end: SessionEnd) {
        if let Ok(mut state) = self.state.lock() {
            state.session.get_or_insert(end);
        }
    }

    pub(super) fn session_end(&self) -> Option<SessionEnd> {
        self.state.lock().ok().and_then(|state| state.session)
    }
}

/// Ends the connect's sign-in wait when dropped.
pub(super) struct SignInWait<'a>(pub(super) &'a AuthBanners);

impl Drop for SignInWait<'_> {
    fn drop(&mut self) {
        self.0.end();
    }
}

pub(super) fn disconnect_cause(
    reason: &russh::client::DisconnectReason<TransportError>,
) -> (EndCause, String) {
    match reason {
        russh::client::DisconnectReason::ReceivedDisconnect(info) => (
            EndCause::RemoteDisconnect,
            format!("{:?}", info.reason_code),
        ),
        russh::client::DisconnectReason::Error(error) => match russh_error(error) {
            // After the handshake this is only ever a local close.
            Some(russh::Error::Disconnect) => (EndCause::LocalClose, "session".into()),
            Some(russh::Error::IO(error)) if error.kind() == std::io::ErrorKind::UnexpectedEof => {
                (EndCause::RemoteEof, String::new())
            }
            Some(russh::Error::IO(error)) => (EndCause::ReadError, format!("{:?}", error.kind())),
            _ => (EndCause::Unknown, "session".into()),
        },
    }
}

/// What a session's end means to an auth chain still running.
pub(super) fn session_end(reason: &russh::client::DisconnectReason<TransportError>) -> SessionEnd {
    match reason {
        russh::client::DisconnectReason::ReceivedDisconnect(_) => SessionEnd::ByServer,
        // The server's failure reply listed no method left to try.
        russh::client::DisconnectReason::Error(error)
            if matches!(russh_error(error), Some(russh::Error::NoAuthMethod)) =>
        {
            SessionEnd::ByServer
        }
        russh::client::DisconnectReason::Error(_) => SessionEnd::Lost,
    }
}

impl Drop for ClientHandler {
    fn drop(&mut self) {
        // russh skips `disconnected` when its own socket shutdown fails.
        // An earlier recorded cause wins, so this only fills that gap.
        self.activity.stats.end(EndCause::Unknown, String::new());
        self.banners.session_ended(SessionEnd::Lost);
        // Wakes the heartbeat even when the connection is parked idle.
        self.closed.send_replace(true);
    }
}

impl russh::client::Handler for ClientHandler {
    type Error = TransportError;

    async fn data(
        &mut self,
        _channel: russh::ChannelId,
        data: &[u8],
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.activity.received();
        self.activity.stats.payload(data.len());
        Ok(())
    }

    async fn extended_data(
        &mut self,
        _channel: russh::ChannelId,
        _ext: u32,
        data: &[u8],
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.activity.received();
        self.activity.stats.payload(data.len());
        Ok(())
    }

    async fn window_adjusted(
        &mut self,
        _channel: russh::ChannelId,
        _new_size: u32,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.activity.stats.window_adjusted();
        Ok(())
    }

    fn adjust_window(&mut self, _channel: russh::ChannelId, window: u32) -> u32 {
        self.activity.stats.window_adjust_sent();
        window
    }

    async fn kex_done(
        &mut self,
        _shared_secret: Option<&[u8]>,
        names: &russh::Names,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        self.activity.stats.key_exchanged(compressed(names));
        self.clock.key_exchanged();
        Ok(())
    }

    /// Records why the session loop ended, then returns exactly what
    /// russh's default does, so disconnect semantics are unchanged.
    async fn disconnected(
        &mut self,
        reason: russh::client::DisconnectReason<Self::Error>,
    ) -> Result<(), Self::Error> {
        let (cause, detail) = disconnect_cause(&reason);
        self.activity.stats.end(cause, detail);
        self.banners.session_ended(session_end(&reason));
        match reason {
            russh::client::DisconnectReason::ReceivedDisconnect(_) => Ok(()),
            russh::client::DisconnectReason::Error(error) => Err(error),
        }
    }

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        // CA trust is explicitly out of scope. Do not turn a host
        // certificate into a plain-key TOFU prompt when russh offers it.
        let PublicKeyOrCertificate::PublicKey {
            key: public_key, ..
        } = server_public_key
        else {
            return Err(TransportError::HostKeySource(HostKeyError::Source(
                "SSH host certificates are not supported".into(),
            )));
        };
        let verifier = Arc::clone(&self.verifier);
        let host = self.host.clone();
        let port = self.port;
        let key = HostKey::from(public_key.clone());
        let verifier_key = key.clone();
        // Local work: however long the trust source takes, the server is
        // not the one keeping the connection waiting.
        let _local = self.clock.local();
        // The trait is deliberately synchronous (reads files / runs the
        // `tailscale` command), hence `spawn_blocking`
        // (`docs/security/host-keys-and-auth.md`).
        let outcome =
            tokio::task::spawn_blocking(move || verifier.verify(&host, port, &verifier_key))
                .await
                .map_err(|e| {
                    TransportError::HostKeySource(HostKeyError::Source(format!(
                        "verifier task failed: {e}"
                    )))
                })??;
        match outcome {
            VerifyOutcome::Trusted => Ok(true),
            VerifyOutcome::Unknown { first_contact } => Err(TransportError::HostKeyUnknown {
                first_contact: Box::new(first_contact),
            }),
            VerifyOutcome::Mismatch {
                expected,
                got,
                source,
            } => Err(TransportError::HostKeyMismatch {
                host: self.host.clone(),
                port: self.port,
                algorithm: key.algorithm(),
                expected,
                got,
                source,
            }),
            VerifyOutcome::Revoked { source } => Err(TransportError::HostKeyRevoked {
                host: self.host.clone(),
                port: self.port,
                algorithm: key.algorithm(),
                fingerprint: key.fingerprint_sha256(),
                source,
            }),
        }
    }

    async fn auth_banner(
        &mut self,
        banner: &str,
        _session: &mut Session,
    ) -> Result<(), Self::Error> {
        if self.banners.received(banner) {
            self.clock.hold();
        }
        Ok(())
    }
}
