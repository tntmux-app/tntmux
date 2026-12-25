//! Socket setup, handshake deadlines, and wire accounting.

use std::future::Future;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use russh::keys::HashAlg;
use russh::keys::agent::AgentIdentity;
use tokio::time::Instant;

use super::heartbeat::KEEPALIVE_TIMEOUT;
use crate::energy::{ConnectionStats, EndCause};
use crate::transport::{TransportError, UnreachableKind, unreachable_from_io};

/// How long a connect waits on a silent server once TCP is up. A host
/// that went away mid-handshake (a reboot whose FIN never arrived: the
/// client's bytes were ACKed, so it sends nothing more and never hears an
/// RST) would otherwise hold the connect, and with it the host's pool
/// slot, forever. Only server silence counts, never local work: the host
/// key check, or an agent waiting for the user to approve a signature.
///
/// Until key exchange ends, the heartbeat's reply bound: nothing there
/// waits on anything but the server's own code.
pub(super) const EXCHANGE_SILENCE: Duration = KEEPALIVE_TIMEOUT;
/// During authentication, sshd's own default `LoginGraceTime`: a reply can
/// wait on PAM (a push second factor) or a slow user lookup, and sshd
/// drops an unauthenticated connection after this anyway.
const AUTH_SILENCE: Duration = Duration::from_secs(120);
/// A check-mode login held for a browser sign-in: tailssh answers when the
/// user signs in or after 30 minutes. Past that, its host is gone.
const SIGN_IN_HOLD: Duration = Duration::from_secs(35 * 60);

/// The silence bounds of one connect (see [`EXCHANGE_SILENCE`]).
#[derive(Debug, Clone, Copy)]
pub(super) struct SilenceBounds {
    pub(super) exchange: Duration,
    pub(super) auth: Duration,
    pub(super) hold: Duration,
}

pub(super) const SILENCE: SilenceBounds = SilenceBounds {
    exchange: EXCHANGE_SILENCE,
    auth: AUTH_SILENCE,
    hold: SIGN_IN_HOLD,
};

/// Same TCP/DNS/IPv4/IPv6 path as russh::client::connect. Keep a duplicate
/// descriptor only for shutdown: dropping/expiring a connection must not
/// depend on russh draining its command queue or finishing a blocked write.
pub(super) async fn connect_socket(
    host: &str,
    port: u16,
) -> Result<(tokio::net::TcpStream, Arc<SocketShutdown>), TransportError> {
    let socket = tokio::net::TcpStream::connect((host, port))
        .await
        .map_err(unreachable_from_io)?;
    // Like russh, treat TCP_NODELAY as best effort.
    let _ = socket.set_nodelay(true);
    let socket = socket.into_std().map_err(unreachable_from_io)?;
    let shutdown = Arc::new(SocketShutdown(
        socket.try_clone().map_err(unreachable_from_io)?,
    ));
    let socket = tokio::net::TcpStream::from_std(socket).map_err(unreachable_from_io)?;
    Ok((socket, shutdown))
}

/// When a connect last heard from its server, and what it is waiting on:
/// key exchange or authentication, a check-mode sign-in, or local work
/// (which stops the server's bound; its own is the authentication one,
/// past which sshd has dropped the login anyway). See [`EXCHANGE_SILENCE`].
pub(super) struct HandshakeClock {
    state: Mutex<HandshakeState>,
    /// Wakes [`server_silent`] after a change that can bring its deadline
    /// forward; a change while it isn't waiting leaves a permit.
    changed: tokio::sync::Notify,
}

struct HandshakeState {
    /// The last server bytes, the start of the last auth request, or the
    /// end of the last local step.
    progress: Instant,
    local: usize,
    /// When the running local work began.
    local_since: Option<Instant>,
    /// Key exchange has ended.
    authenticating: bool,
    /// Since a check-mode banner offered a sign-in link, until the server's
    /// next bytes or the auth chain's next request end the hold.
    held: Option<Instant>,
}

impl HandshakeClock {
    pub(super) fn new() -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(HandshakeState {
                progress: Instant::now(),
                local: 0,
                local_since: None,
                authenticating: false,
                held: None,
            }),
            changed: tokio::sync::Notify::new(),
        })
    }

    fn update(&self, change: impl FnOnce(&mut HandshakeState)) {
        change(&mut self.state.lock().expect("handshake lock poisoned"));
        self.changed.notify_one();
    }

    /// Server bytes arrived: they end any hold. Every read lands here, for
    /// the connection's whole life, so only a hold's end wakes the waiter.
    fn heard(&self) {
        let ended_hold = {
            let mut state = self.state.lock().expect("handshake lock poisoned");
            state.progress = Instant::now();
            state.held.take().is_some()
        };
        if ended_hold {
            self.changed.notify_one();
        }
    }

    /// The auth chain starts its next request: any hold was answered (its
    /// reply can arrive with the banner), and the server owes a reply
    /// from now.
    pub(super) fn requesting(&self) {
        self.update(|state| {
            state.held = None;
            state.progress = Instant::now();
        });
    }

    pub(super) fn key_exchanged(&self) {
        self.update(|state| state.authenticating = true);
    }

    /// A check-mode banner offered a sign-in link: the server holds the
    /// login until the user signs in.
    pub(super) fn hold(&self) {
        self.update(|state| state.held = Some(Instant::now()));
    }

    /// Stops the bound until the returned guard drops.
    pub(super) fn local(self: &Arc<Self>) -> LocalStep {
        self.update(|state| {
            if state.local == 0 {
                state.local_since = Some(Instant::now());
            }
            state.local += 1;
        });
        LocalStep(Arc::clone(self))
    }

    /// When the bound now applying runs out, and what it waits on.
    pub(super) fn deadline(&self, bounds: SilenceBounds) -> (Instant, Stalled) {
        let state = self.state.lock().expect("handshake lock poisoned");
        match (state.local_since, state.held) {
            (Some(since), _) => (since + bounds.auth, Stalled::Local(bounds.auth)),
            (None, Some(since)) => (since + bounds.hold, Stalled::Server(bounds.hold)),
            (None, None) if state.authenticating => {
                (state.progress + bounds.auth, Stalled::Server(bounds.auth))
            }
            (None, None) => (
                state.progress + bounds.exchange,
                Stalled::Server(bounds.exchange),
            ),
        }
    }
}

/// What a connect gave up waiting on, and for how long.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum Stalled {
    /// The server said nothing.
    Server(Duration),
    /// Local work (the host key check, the agent) never finished.
    Local(Duration),
}

pub(super) struct LocalStep(Arc<HandshakeClock>);

impl Drop for LocalStep {
    fn drop(&mut self) {
        self.0.update(|state| {
            state.local -= 1;
            if state.local == 0 {
                state.local_since = None;
            }
            state.progress = Instant::now();
        });
    }
}

/// An agent whose signing is local work: it may wait for the user to
/// approve (a confirm prompt, Touch ID, a security key's touch).
pub(super) struct LocalSigner<'a, S> {
    pub(super) inner: &'a mut S,
    pub(super) clock: Arc<HandshakeClock>,
}

impl<S: russh::Signer + Send> russh::Signer for LocalSigner<'_, S> {
    type Error = S::Error;

    fn auth_sign(
        &mut self,
        key: &AgentIdentity,
        hash_alg: Option<HashAlg>,
        to_sign: Vec<u8>,
    ) -> impl Future<Output = Result<Vec<u8>, Self::Error>> + Send {
        let clock = Arc::clone(&self.clock);
        let sign = self.inner.auth_sign(key, hash_alg, to_sign);
        async move {
            let _local = clock.local();
            sign.await
        }
    }
}

/// Resolves once the bound now applying runs out: the server said
/// nothing while the client waited on it, or local work never finished.
/// Bytes still unread in the socket (the process was stalled past the
/// deadline) are not silence.
pub(super) async fn server_silent(
    clock: &HandshakeClock,
    bounds: SilenceBounds,
    socket: &SocketShutdown,
) -> Stalled {
    loop {
        let changed = clock.changed.notified();
        let (deadline, stalled) = clock.deadline(bounds);
        if deadline > Instant::now() {
            tokio::select! {
                () = changed => {}
                () = tokio::time::sleep_until(deadline) => {}
            }
        } else if matches!(stalled, Stalled::Server(_)) && socket.readable() {
            clock.heard();
        } else {
            return stalled;
        }
    }
}

/// A connect that stalled. A silent server is unreachable by timeout,
/// which callers retry like a TCP connect that timed out; its last auth
/// banner is kept, since it can explain the wait (a sign-in this client
/// didn't recognize). Stuck local work is a local failure.
pub(super) fn handshake_silent(stalled: Stalled, banner: Option<String>) -> TransportError {
    match stalled {
        Stalled::Server(bound) => {
            let mut message = format!(
                "the server sent nothing for {} s during the SSH handshake",
                bound.as_secs()
            );
            if let Some(banner) = banner {
                message.push_str("; its banner: ");
                message.push_str(banner.trim());
            }
            TransportError::Unreachable {
                kind: UnreachableKind::Timeout,
                source: std::io::Error::new(std::io::ErrorKind::TimedOut, message),
            }
        }
        Stalled::Local(bound) => TransportError::Io(std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            format!(
                "the SSH handshake waited {} s on this device (the host key check or the SSH agent)",
                bound.as_secs()
            ),
        )),
    }
}

pub(super) struct SocketShutdown(pub(super) std::net::TcpStream);

impl SocketShutdown {
    pub(super) fn close(&self) {
        let _ = self.0.shutdown(std::net::Shutdown::Both);
    }

    /// Whether the server's bytes (or its EOF) wait unread. Never blocks:
    /// the descriptor is tokio's, non-blocking.
    pub(super) fn readable(&self) -> bool {
        let _ = self.0.set_nonblocking(true);
        self.0.peek(&mut [0u8; 1]).is_ok()
    }
}

impl Drop for SocketShutdown {
    fn drop(&mut self) {
        self.close();
    }
}

/// Counts the encrypted bytes a connection reads and writes, and
/// attributes them to its dormant or active state at that moment.
pub(super) struct CountingStream<S> {
    pub(super) inner: S,
    pub(super) stats: Arc<ConnectionStats>,
    pub(super) clock: Arc<HandshakeClock>,
}

impl<S> CountingStream<S> {
    /// A reset can surface on write first (russh may flush before it reads).
    fn written(&self, polled: &std::task::Poll<std::io::Result<usize>>) {
        match polled {
            std::task::Poll::Ready(Ok(written)) => self.stats.wire_written(*written),
            std::task::Poll::Ready(Err(error)) => self.stats.write_failed(error),
            std::task::Poll::Pending => {}
        }
    }
}

impl<S: tokio::io::AsyncRead + Unpin> tokio::io::AsyncRead for CountingStream<S> {
    fn poll_read(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        buf: &mut tokio::io::ReadBuf<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let room = buf.remaining();
        let polled = std::pin::Pin::new(&mut self.inner).poll_read(cx, buf);
        let read = buf.filled().len() - before;
        match &polled {
            _ if read > 0 => {
                self.stats.wire_read(read);
                self.clock.heard();
            }
            // The first remote cause the session sees; local and probe
            // causes are recorded before the client's own shutdown, so they
            // win.
            std::task::Poll::Ready(Ok(())) if room > 0 => {
                self.stats.end(EndCause::RemoteEof, String::new())
            }
            std::task::Poll::Ready(Err(error)) => self.stats.read_failed(error),
            _ => {}
        }
        polled
    }
}

impl<S: tokio::io::AsyncWrite + Unpin> tokio::io::AsyncWrite for CountingStream<S> {
    fn poll_write(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        data: &[u8],
    ) -> std::task::Poll<std::io::Result<usize>> {
        let polled = std::pin::Pin::new(&mut self.inner).poll_write(cx, data);
        self.written(&polled);
        polled
    }

    fn poll_write_vectored(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
        bufs: &[std::io::IoSlice<'_>],
    ) -> std::task::Poll<std::io::Result<usize>> {
        let polled = std::pin::Pin::new(&mut self.inner).poll_write_vectored(cx, bufs);
        self.written(&polled);
        polled
    }

    fn is_write_vectored(&self) -> bool {
        self.inner.is_write_vectored()
    }

    fn poll_flush(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        let polled = std::pin::Pin::new(&mut self.inner).poll_flush(cx);
        if let std::task::Poll::Ready(Err(error)) = &polled {
            self.stats.write_failed(error);
        }
        polled
    }

    fn poll_shutdown(
        mut self: std::pin::Pin<&mut Self>,
        cx: &mut std::task::Context<'_>,
    ) -> std::task::Poll<std::io::Result<()>> {
        std::pin::Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}
