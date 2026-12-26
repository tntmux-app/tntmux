use std::borrow::Cow;
use std::future::Future;
use std::io;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::task::{Context, Poll};
use std::time::Duration;

use russh::keys::HashAlg;
use russh::keys::agent::AgentIdentity;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::sync::oneshot;
use tokio::time::Instant;

use super::RusshTransport;
use super::fixtures_tests::{
    AcceptNone, CHECK_BANNER, FixedVerifier, RecordedPrompts, SavedPasswords, local_host,
    serve_once, test_key,
};
use super::handshake::{
    HandshakeClock, LocalSigner, SILENCE, SilenceBounds, SocketShutdown, Stalled, server_silent,
};
use crate::hostkey::{HostKey, HostKeyError, HostKeyVerifier, VerifyOutcome};
use crate::transport::{Connection, Host, Transport, TransportError, UnreachableKind};

/// Wraps a server socket so the test can hold a reply after `USERAUTH_BANNER`.
///
/// russh's server writes `USERAUTH_BANNER` into its reply buffer on the first
/// `USERAUTH_REQUEST` and flushes that buffer only after the auth handler
/// returns. Negotiating `aes256-gcm@openssh.com` keeps each packet's 4-byte
/// length unencrypted (`4 + len + 16` bytes on the wire), so once the handler
/// arms the hold this stream forwards the banner packet immediately and holds
/// the reply packet behind it until `release` resolves.
struct HoldAfterBanner<S> {
    inner: S,
    armed: Arc<AtomicBool>,
    release: Option<oneshot::Receiver<()>>,
    state: HoldState,
}

enum HoldState {
    PassThrough,
    ForwardingBanner {
        header: [u8; 4],
        header_len: usize,
        remaining: Option<usize>,
    },
    Holding,
    Released,
}

impl<S: AsyncRead + Unpin> AsyncRead for HoldAfterBanner<S> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_read(cx, buf)
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for HoldAfterBanner<S> {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        let this = self.get_mut();
        if matches!(this.state, HoldState::PassThrough) && this.armed.load(Ordering::Acquire) {
            this.state = HoldState::ForwardingBanner {
                header: [0; 4],
                header_len: 0,
                remaining: None,
            };
        }
        match &mut this.state {
            HoldState::PassThrough | HoldState::Released => {
                Pin::new(&mut this.inner).poll_write(cx, buf)
            }
            HoldState::ForwardingBanner {
                header,
                header_len,
                remaining,
            } => {
                if remaining.is_none() {
                    let need = 4 - *header_len;
                    if buf.len() < need {
                        let written = match Pin::new(&mut this.inner).poll_write(cx, buf) {
                            Poll::Ready(Ok(n)) => n,
                            other => return other,
                        };
                        header[*header_len..*header_len + written].copy_from_slice(&buf[..written]);
                        *header_len += written;
                        return Poll::Ready(Ok(written));
                    }
                    header[*header_len..4].copy_from_slice(&buf[..need]);
                    let packet_len = u32::from_be_bytes(*header) as usize;
                    *remaining = Some(
                        need.checked_add(packet_len)
                            .and_then(|n| n.checked_add(16))
                            .expect("banner packet length fits in usize"),
                    );
                }
                let rem = remaining.as_mut().expect("packet length decoded");
                let chunk = &buf[..buf.len().min(*rem)];
                match Pin::new(&mut this.inner).poll_write(cx, chunk) {
                    Poll::Ready(Ok(n)) => {
                        *rem -= n;
                        if *rem == 0 {
                            this.state = HoldState::Holding;
                        }
                        Poll::Ready(Ok(n))
                    }
                    other => other,
                }
            }
            HoldState::Holding => match this.release.as_mut() {
                Some(release) => match Pin::new(release).poll(cx) {
                    Poll::Ready(Ok(())) => {
                        this.release = None;
                        this.state = HoldState::Released;
                        Pin::new(&mut this.inner).poll_write(cx, buf)
                    }
                    Poll::Ready(Err(_)) => {
                        this.release = None;
                        Poll::Pending
                    }
                    Poll::Pending => Poll::Pending,
                },
                None => Poll::Pending,
            },
        }
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.inner).poll_shutdown(cx)
    }
}

/// Runs one russh server connection whose socket forwards `USERAUTH_BANNER`
/// immediately and holds the following auth reply until `release` fires.
async fn serve_held_banner<H: russh::server::Handler + Send + 'static>(
    handler: H,
    armed: Arc<AtomicBool>,
    release: Option<oneshot::Receiver<()>>,
) -> (u16, tntmux_testkit::TestTask<()>) {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let key = ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[9; 32])),
        "",
    )
    .unwrap();
    let mut config = russh::server::Config::default();
    config.keys = vec![key];
    config.auth_rejection_time = Duration::ZERO;
    config.auth_rejection_time_initial = Some(Duration::ZERO);
    config.preferred = russh::Preferred {
        cipher: Cow::Borrowed(&[russh::cipher::AES_256_GCM]),
        compression: Cow::Borrowed(&[russh::compression::NONE]),
        ..russh::Preferred::DEFAULT
    };
    let config = Arc::new(config);
    let server = tntmux_testkit::spawn(async move {
        let Ok((socket, _)) = listener.accept().await else {
            return;
        };
        let _ = socket.set_nodelay(true);
        let stream = HoldAfterBanner {
            inner: socket,
            armed,
            release,
            state: HoldState::PassThrough,
        };
        if let Ok(session) = russh::server::run_stream(config, stream, handler).await {
            let _ = session.await;
        }
    });
    (port, server)
}

/// An SSH server that behaves like tailssh in check mode: the auth
/// banner carries the link and the `none` reply is held until the
/// test releases it.
struct HeldLoginServer {
    armed: Arc<AtomicBool>,
}

impl russh::server::Handler for HeldLoginServer {
    type Error = russh::Error;

    async fn authentication_banner(&mut self) -> Result<Option<String>, Self::Error> {
        Ok(Some(CHECK_BANNER.into()))
    }

    async fn auth_none(&mut self, _user: &str) -> Result<russh::server::Auth, Self::Error> {
        self.armed.store(true, Ordering::Release);
        Ok(russh::server::Auth::Accept)
    }
}

/// Starts a login that the server holds until the returned sender fires. Returns that sender, the client's
/// connect, and the server, which runs until the test drops it.
async fn held_login(
    prompts: &Arc<RecordedPrompts>,
) -> (
    oneshot::Sender<()>,
    tntmux_testkit::TestTask<Result<Arc<dyn Connection>, TransportError>>,
    tntmux_testkit::TestTask<()>,
) {
    held_login_within(prompts, SILENCE).await
}

/// [`held_login`], its connect bounding server silence by `silence`.
async fn held_login_within(
    prompts: &Arc<RecordedPrompts>,
    silence: SilenceBounds,
) -> (
    oneshot::Sender<()>,
    tntmux_testkit::TestTask<Result<Arc<dyn Connection>, TransportError>>,
    tntmux_testkit::TestTask<()>,
) {
    let (release, held) = oneshot::channel();
    let armed = Arc::new(AtomicBool::new(false));
    let (port, server) = serve_held_banner(
        HeldLoginServer {
            armed: Arc::clone(&armed),
        },
        armed,
        Some(held),
    )
    .await;
    let mut transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))))
        .with_sign_in_prompts(prompts.clone());
    transport.silence = silence;
    let host = Host {
        name: "127.0.0.1".into(),
        port: Some(port),
        user: Some("tim".into()),
        ..Default::default()
    };
    let connect = tntmux_testkit::spawn(async move { transport.connect(&host).await });
    (release, connect, server)
}

#[tokio::test]
async fn held_check_mode_login_offers_the_link_and_continues_after_sign_in() {
    let prompts = Arc::new(RecordedPrompts::default());
    let (release, connect, _server) = held_login(&prompts).await;
    let events = prompts.wait_for(1).await;
    assert!(
        events[0].starts_with("required tim@127.0.0.1:")
            && events[0].ends_with(" https://login.tailscale.com/a/abc123def"),
        "{events:?}"
    );
    // The login is still held: the connect has not returned.
    tokio::time::sleep(Duration::from_millis(50)).await;
    assert!(!connect.is_finished());
    // Signing in releases the hold and the same connect succeeds.
    release.send(()).unwrap();
    let connection = connect.await.expect("login continues after sign-in");
    let events = prompts.events();
    assert_eq!(events.len(), 2, "{events:?}");
    assert_eq!(events[1], "finished", "{events:?}");
    drop(connection);
}

#[tokio::test]
async fn abandoned_held_login_still_ends_the_wait() {
    let prompts = Arc::new(RecordedPrompts::default());
    let (_release, connect, _server) = held_login(&prompts).await;
    prompts.wait_for(1).await;
    connect.abort();
    let events = prompts.wait_for(2).await;
    assert_eq!(events[1], "finished", "{events:?}");
}

// --- server silence during the handshake (a host gone mid-connect) ---

/// Long enough that a loaded CI machine's scheduling never looks like
/// a silent loopback server.
const SHORT_SILENCE: Duration = Duration::from_secs(1);

const SHORT: SilenceBounds = SilenceBounds {
    exchange: SHORT_SILENCE,
    auth: SHORT_SILENCE,
    hold: SHORT_SILENCE,
};

fn short_transport(silence: SilenceBounds) -> RusshTransport {
    let mut transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))));
    transport.silence = silence;
    transport
}

fn assert_silent_for(error: &TransportError, bound: Duration) {
    assert!(
        matches!(
            error,
            TransportError::Unreachable {
                kind: UnreachableKind::Timeout,
                ..
            }
        ),
        "{error:?}"
    );
    let said = format!(
        "the server sent nothing for {} s during the SSH handshake",
        bound.as_secs()
    );
    assert!(error.to_string().contains(&said), "{error}");
}

async fn failed_connect(transport: &RusshTransport, port: u16) -> TransportError {
    tokio::time::timeout(
        Duration::from_secs(20),
        transport.connect(&local_host(port)),
    )
    .await
    .expect("a silent server must not hold the connect")
    .err()
    .expect("no session without the server")
}

#[tokio::test]
async fn a_server_closing_before_its_version_is_unreachable() {
    use tokio::io::AsyncBufReadExt;

    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let server = async {
        let (socket, _) = listener.accept().await.unwrap();
        // Drain the client's version before closing so it sees an EOF, not a TCP reset.
        let mut socket = tokio::io::BufReader::new(socket);
        let mut version = String::new();
        socket.read_line(&mut version).await.unwrap();
        assert!(version.starts_with("SSH-2.0-"));
        socket.shutdown().await.unwrap();
    };
    let transport = RusshTransport::new(Arc::new(FixedVerifier(Ok(VerifyOutcome::Trusted))));
    let host = local_host(port);
    let (result, ()) = tokio::time::timeout(Duration::from_secs(20), async {
        tokio::join!(transport.connect(&host), server)
    })
    .await
    .expect("the disconnect test must finish");
    let error = result.err().expect("no session without the server");
    let TransportError::Unreachable { kind, source } = error else {
        panic!("expected an unreachable host, got {error:?}");
    };
    assert_eq!(kind, UnreachableKind::Reset);
    assert!(matches!(
        source.get_ref().and_then(|cause| cause.downcast_ref()),
        Some(russh::Error::Disconnect)
    ));
}

/// A host that rebooted after accepting the connection: it sent its
/// version line, took (ACKed) whatever came next, and never answered.
#[tokio::test]
async fn a_server_gone_silent_mid_handshake_fails_the_connect_as_a_timeout() {
    use tokio::io::AsyncReadExt;
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let (ended, closed) = oneshot::channel();
    let _server = tntmux_testkit::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        socket.write_all(b"SSH-2.0-OpenSSH_9.6\r\n").await.unwrap();
        let mut buf = [0u8; 4096];
        // Swallow the client's version line and KEXINIT until it hangs up.
        while socket.read(&mut buf).await.is_ok_and(|n| n > 0) {}
        let _ = ended.send(());
    });
    let started = Instant::now();
    let error = failed_connect(&short_transport(SHORT), port).await;
    assert!(started.elapsed() >= SHORT_SILENCE);
    assert_silent_for(&error, SHORT_SILENCE);
    // The socket is closed: nothing is left parked on it.
    tokio::time::timeout(Duration::from_secs(10), closed)
        .await
        .expect("the abandoned socket is closed")
        .unwrap();
}

/// A server that shows `banner` and then never answers the login,
/// as a host gone mid-authentication would.
struct SilentLogin {
    banner: &'static str,
    armed: Arc<AtomicBool>,
}

impl russh::server::Handler for SilentLogin {
    type Error = russh::Error;

    async fn authentication_banner(&mut self) -> Result<Option<String>, Self::Error> {
        Ok(Some(self.banner.into()))
    }

    async fn auth_none(&mut self, _user: &str) -> Result<russh::server::Auth, Self::Error> {
        self.armed.store(true, Ordering::Release);
        Ok(russh::server::Auth::reject())
    }
}

#[tokio::test]
async fn silence_while_authenticating_has_its_longer_bound_and_keeps_the_banner() {
    let armed = Arc::new(AtomicBool::new(false));
    let (port, _server) = serve_held_banner(
        SilentLogin {
            banner: "Approve this login on your phone.\n",
            armed: Arc::clone(&armed),
        },
        armed,
        None,
    )
    .await;
    let bounds = SilenceBounds {
        auth: SHORT_SILENCE * 2,
        ..SHORT
    };
    let started = Instant::now();
    let error = failed_connect(&short_transport(bounds), port).await;
    assert!(
        started.elapsed() >= bounds.auth,
        "key exchange's bound applied"
    );
    assert_silent_for(&error, bounds.auth);
    assert!(
        error
            .to_string()
            .ends_with("; its banner: Approve this login on your phone."),
        "{error}"
    );
}

#[tokio::test]
async fn a_check_mode_login_held_for_a_sign_in_outlasts_the_silence_bound() {
    let prompts = Arc::new(RecordedPrompts::default());
    let bounds = SilenceBounds {
        hold: SILENCE.hold,
        ..SHORT
    };
    let (release, connect, _server) = held_login_within(&prompts, bounds).await;
    prompts.wait_for(1).await;
    tokio::time::sleep(SHORT_SILENCE * 2).await;
    assert!(!connect.is_finished(), "a held login is not a dead server");
    release.send(()).unwrap();
    let connection = connect.await.expect("login continues after sign-in");
    drop(connection);
}

#[tokio::test]
async fn a_sign_in_hold_that_never_ends_is_capped() {
    let prompts = Arc::new(RecordedPrompts::default());
    let bounds = SilenceBounds {
        hold: SHORT_SILENCE * 2,
        exchange: SILENCE.exchange,
        auth: SILENCE.auth,
    };
    let (_release, connect, _server) = held_login_within(&prompts, bounds).await;
    prompts.wait_for(1).await;
    let error = tokio::time::timeout(Duration::from_secs(20), connect)
        .await
        .expect("a hold whose host went away must end")
        .err()
        .expect("no session");
    assert_silent_for(&error, bounds.hold);
    assert_eq!(prompts.wait_for(2).await[1], "finished");
}

/// tailssh's check mode, then a password login nothing ever answers.
struct HoldThenSilent {
    armed: Arc<AtomicBool>,
}

impl russh::server::Handler for HoldThenSilent {
    type Error = russh::Error;

    async fn authentication_banner(&mut self) -> Result<Option<String>, Self::Error> {
        Ok(Some(CHECK_BANNER.into()))
    }

    async fn auth_none(&mut self, _user: &str) -> Result<russh::server::Auth, Self::Error> {
        self.armed.store(true, Ordering::Release);
        Ok(russh::server::Auth::reject())
    }

    async fn auth_password(
        &mut self,
        _user: &str,
        _password: &str,
    ) -> Result<russh::server::Auth, Self::Error> {
        std::future::pending().await
    }
}

#[tokio::test]
async fn a_hold_ends_with_its_reply_and_the_login_is_bounded_again() {
    let (release, held) = oneshot::channel();
    let armed = Arc::new(AtomicBool::new(false));
    let (port, _server) = serve_held_banner(
        HoldThenSilent {
            armed: Arc::clone(&armed),
        },
        armed,
        Some(held),
    )
    .await;
    let prompts = Arc::new(RecordedPrompts::default());
    let transport = short_transport(SilenceBounds {
        hold: SILENCE.hold,
        ..SHORT
    })
    .with_sign_in_prompts(prompts.clone())
    .with_credentials(SavedPasswords::with("pw-1", "secret"));
    let host = Host {
        password_id: Some("pw-1".into()),
        ..local_host(port)
    };
    let connect = tntmux_testkit::spawn(async move { transport.connect(&host).await });
    prompts.wait_for(1).await;
    // Long enough that the bound waits on the hold's own deadline.
    tokio::time::sleep(SHORT_SILENCE * 2).await;
    release.send(()).unwrap();
    let error = tokio::time::timeout(Duration::from_secs(20), connect)
        .await
        .expect("a login after the hold is bounded again")
        .err()
        .expect("no session");
    assert_silent_for(&error, SHORT_SILENCE);
}

#[derive(Debug)]
struct NoSigner;

impl From<russh::SendError> for NoSigner {
    fn from(_: russh::SendError) -> Self {
        Self
    }
}

/// An agent that records whether the connect's bound was stopped
/// while it signed.
struct WatchedAgent(Arc<HandshakeClock>, Arc<AtomicBool>);

impl russh::Signer for WatchedAgent {
    type Error = NoSigner;

    fn auth_sign(
        &mut self,
        _key: &AgentIdentity,
        _hash_alg: Option<HashAlg>,
        _to_sign: Vec<u8>,
    ) -> impl Future<Output = Result<Vec<u8>, Self::Error>> + Send {
        let (clock, stopped) = (Arc::clone(&self.0), Arc::clone(&self.1));
        async move {
            let local = matches!(clock.deadline(SILENCE).1, Stalled::Local(_));
            stopped.store(local, Ordering::SeqCst);
            Ok(Vec::new())
        }
    }
}

#[tokio::test]
async fn an_agent_signing_is_local_work() {
    use russh::Signer as _;
    let clock = HandshakeClock::new();
    let stopped = Arc::new(AtomicBool::new(false));
    let mut agent = WatchedAgent(Arc::clone(&clock), Arc::clone(&stopped));
    let mut signer = LocalSigner {
        inner: &mut agent,
        clock: Arc::clone(&clock),
    };
    let identity = AgentIdentity::PublicKey {
        key: test_key(),
        comment: String::new(),
    };
    signer.auth_sign(&identity, None, Vec::new()).await.unwrap();
    assert!(
        stopped.load(Ordering::SeqCst),
        "the bound ran while the agent signed"
    );
    let (deadline, stalled) = clock.deadline(SILENCE);
    assert_eq!(stalled, Stalled::Server(SILENCE.exchange));
    assert!(deadline > Instant::now() + SILENCE.exchange - Duration::from_secs(5));
}

#[tokio::test]
async fn the_next_auth_request_ends_a_hold() {
    let clock = HandshakeClock::new();
    clock.key_exchanged();
    clock.hold();
    assert_eq!(clock.deadline(SILENCE).1, Stalled::Server(SILENCE.hold));
    clock.requesting();
    let (deadline, stalled) = clock.deadline(SILENCE);
    assert_eq!(stalled, Stalled::Server(SILENCE.auth));
    assert!(deadline > Instant::now() + SILENCE.auth - Duration::from_secs(5));
}

/// A process stalled past the deadline (a debugger, the cached-app
/// freezer) wakes with the server's reply still unread in the socket.
#[tokio::test]
async fn unread_server_bytes_are_not_silence() {
    use std::io::{Read, Write};
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let mut client = std::net::TcpStream::connect(listener.local_addr().unwrap()).unwrap();
    let (mut server, _) = listener.accept().unwrap();
    let socket = SocketShutdown(client.try_clone().unwrap());
    assert!(!socket.readable());
    let bounds = SilenceBounds {
        exchange: Duration::from_millis(50),
        ..SHORT
    };
    let clock = HandshakeClock::new();
    server.write_all(b"x").unwrap();
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(socket.readable());
    // Past the deadline, but the reply is there: still waiting.
    tokio::time::timeout(
        Duration::from_millis(300),
        server_silent(&clock, bounds, &socket),
    )
    .await
    .expect_err("unread bytes are not silence");
    client.set_nonblocking(false).unwrap();
    client.read_exact(&mut [0u8; 1]).unwrap();
    assert!(!socket.readable());
    let bound = tokio::time::timeout(
        Duration::from_secs(5),
        server_silent(&clock, bounds, &socket),
    )
    .await
    .expect("silence once the bytes are read");
    assert_eq!(bound, Stalled::Server(bounds.exchange));
    // The server hanging up is not silence either: the handshake ends.
    drop(server);
    tokio::time::sleep(Duration::from_millis(100)).await;
    assert!(socket.readable());
}

/// A trust source that takes its time (the desktop's runs the
/// `tailscale` command) before trusting the key.
struct SlowVerifier(Duration);
impl HostKeyVerifier for SlowVerifier {
    fn verify(&self, _h: &str, _p: u16, _k: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        #[expect(
            clippy::disallowed_methods,
            reason = "a trust source blocks its thread while it checks, and the silence bound it must outlast runs on a real socket's clock"
        )]
        std::thread::sleep(self.0);
        Ok(VerifyOutcome::Trusted)
    }
}

#[tokio::test]
async fn a_slow_host_key_check_is_not_server_silence() {
    use ssh_key::private::{Ed25519Keypair, KeypairData};
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let port = listener.local_addr().unwrap().port();
    let key = ssh_key::PrivateKey::new(
        KeypairData::Ed25519(Ed25519Keypair::from_seed(&[9; 32])),
        "",
    )
    .unwrap();
    let mut config = russh::server::Config::default();
    config.keys = vec![key];
    let config = Arc::new(config);
    let _server = tntmux_testkit::spawn(async move {
        let (socket, _) = listener.accept().await.unwrap();
        let session = russh::server::run_stream(config, socket, AcceptNone)
            .await
            .unwrap();
        let _ = session.await;
    });
    let mut transport = RusshTransport::new(Arc::new(SlowVerifier(SHORT_SILENCE * 2)));
    // The server's 1 s bound stops; local work has the auth bound.
    transport.silence = SilenceBounds {
        auth: SHORT_SILENCE * 5,
        ..SHORT
    };
    let connection = tokio::time::timeout(
        Duration::from_secs(10),
        transport.connect(&local_host(port)),
    )
    .await
    .unwrap()
    .expect("a slow trust source is local work, not a silent server");
    drop(connection);
}

/// A trust source that never answers, until the test drops its gate.
struct StuckVerifier(std::sync::Mutex<std::sync::mpsc::Receiver<()>>);
impl HostKeyVerifier for StuckVerifier {
    fn verify(&self, _h: &str, _p: u16, _k: &HostKey) -> Result<VerifyOutcome, HostKeyError> {
        let _ = self.0.lock().unwrap().recv();
        Ok(VerifyOutcome::Trusted)
    }
}

/// A trust source that never answers (on desktop, a wedged tailscaled
/// under `tailscale status`) still ends the connect, as a local failure.
#[tokio::test]
async fn stuck_local_work_is_capped_by_the_auth_bound() {
    let (port, _server) = serve_once(AcceptNone).await;
    let (_gate, gate) = std::sync::mpsc::sync_channel(0);
    let mut transport = RusshTransport::new(Arc::new(StuckVerifier(std::sync::Mutex::new(gate))));
    transport.silence = SHORT;
    let error = failed_connect(&transport, port).await;
    assert!(
        matches!(&error, TransportError::Io(e) if e.kind() == std::io::ErrorKind::TimedOut),
        "{error:?}"
    );
    assert!(
        error.to_string().contains("waited 1 s on this device"),
        "{error}"
    );
}
