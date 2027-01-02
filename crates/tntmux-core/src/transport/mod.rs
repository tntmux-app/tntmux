//! Transport layer (ARCHITECTURE.md, "Transport").
//!
//! `Transport` hands out per-host `Connection` handles; a connection
//! runs one-shot commands (`exec`) or long-lived streaming exec
//! channels (`open_stream`, used by control mode). Async-first:
//! russh is async, the mobile core needs async, and the OpenSSH
//! implementation wraps tokio's process API.
//!
//! **Quoting is a transport invariant.** ssh (and russh) join argv into
//! one string and hand it to the *remote shell*, so every argument is
//! shell-quoted by the implementation: no exceptions, no "looks safe"
//! fast path. See [`quote`].

use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use async_trait::async_trait;
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

#[cfg(feature = "desktop-tools")]
pub mod openssh;
#[cfg(feature = "transport-russh")]
pub mod russh;

#[cfg(feature = "desktop-tools")]
pub use openssh::OpenSshTransport;
#[cfg(feature = "transport-russh")]
pub use russh::{RusshTransport, SignInPrompts};

/// A remote host as the transport sees it: an ssh destination (tailnet
/// MagicDNS name, ssh-config alias, or address). Target resolution
/// (deciding *whether* a word names a host) is not the transport's job.
///
/// `port`/`user`/`key_id`/`allow_device_key`/`password_id` are consumed by
/// `RusshTransport` only (defaults: port 22, `$USER`, no key, no
/// password). `OpenSshTransport` ignores them deliberately: on the binary
/// path, ssh config and `with_extra_ssh_options` own user/port/identity,
/// and mixing two sources of truth into one argv is where connection bugs
/// live.
#[derive(Debug, Clone, Default, PartialEq, Eq, Hash)]
pub struct Host {
    pub name: String,
    pub port: Option<u16>,
    pub user: Option<String>,
    /// The id the [`Credentials`] know this host's own imported key by
    /// (Android key hosts). Its private half stays with the app: held in the
    /// keystore, or encrypted with a keystore key. [`DEVICE_KEY_ID`] here
    /// offers nothing: only `allow_device_key` offers the device key.
    pub key_id: Option<String>,
    /// Permission to offer the app's device key, which the [`Credentials`]
    /// hold as [`DEVICE_KEY_ID`]. Defaults to false.
    pub allow_device_key: bool,
    /// The id the [`Credentials`] know this host's saved password by
    /// (Android password hosts). The last resort of the auth chain
    /// (`docs/security/host-keys-and-auth.md`, "Authentication chain"),
    /// after the app device key; the secret itself is fetched only when the
    /// chain reaches it, so `Host` (a pool and session key) never holds it.
    pub password_id: Option<String>,
    /// Explicit SSH agent Unix socket path (for example, 1Password, Secretive,
    /// or another macOS agent) or `"none"` to suppress agent auth; unset falls
    /// back to `SSH_AUTH_SOCK`.
    pub identity_agent: Option<String>,
}

/// The id the [`Credentials`] know the app's device key by.
pub const DEVICE_KEY_ID: &str = "device";

/// Where the auth chain gets secrets (`docs/security/host-keys-and-auth.md`,
/// "Authentication chain"): on Android, the app's
/// Keystore-protected stores. Called on the connecting thread, and only
/// when the chain reaches the method that needs the secret.
pub trait Credentials: Send + Sync {
    /// The saved password for `password_id`; `Ok(None)` when none is saved.
    fn password(&self, password_id: &str) -> Result<Option<Password>, CredentialError>;
    /// The public half of the key `key_id` and how its private half is held;
    /// `Ok(None)` when there's no such key. Nothing secret: the chain asks
    /// for a signature only once the server accepts this public key.
    fn key(&self, key_id: &str) -> Result<Option<CredentialKey>, CredentialError>;
    /// A [`KeyHolding::Held`] key's signature of `data`, raw as the platform
    /// gives it: 64 bytes for Ed25519, PKCS#1 v1.5 for RSA, DER for ECDSA.
    /// `algorithm` is the SSH signature algorithm (`ssh-ed25519`,
    /// `rsa-sha2-256`, `rsa-sha2-512`, `ecdsa-sha2-nistp256` and so on).
    fn sign(&self, key_id: &str, algorithm: &str, data: &[u8]) -> Result<Vec<u8>, CredentialError>;
    /// A [`KeyHolding::Sealed`] key's private half, decrypted for one
    /// signature and dropped (and wiped) after it.
    fn unseal(&self, key_id: &str) -> Result<ssh_key::PrivateKey, CredentialError>;
}

/// How the app holds a key's private half.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyHolding {
    /// The platform keystore holds it and signs with it; it never leaves.
    Held,
    /// Encrypted with a keystore key where the keystore can't hold the key
    /// itself; decrypted for each signature.
    Sealed,
}

/// A key the [`Credentials`] hold: its public half, and how the private half
/// is held.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CredentialKey {
    pub public_key: ssh_key::PublicKey,
    pub holding: KeyHolding,
}

/// Why a saved secret could not be handed over.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CredentialError {
    /// Gone for good (its Keystore key or ciphertext is lost): only the
    /// user can replace it.
    Lost,
    /// Not available now (a busy keystore): a retry may succeed.
    Busy,
}

impl std::fmt::Display for CredentialError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CredentialError::Lost => write!(f, "it can't be decrypted; clear and replace it"),
            CredentialError::Busy => write!(f, "the keystore is busy; try again"),
        }
    }
}

/// An SSH password in transit to the russh auth chain. `Debug` and
/// `Display` are redacted, so the secret never leaks through a log or an
/// error message.
#[derive(Clone, Default, PartialEq, Eq)]
pub struct Password(String);

impl Password {
    pub fn new(secret: String) -> Self {
        Self(secret)
    }

    /// The secret, for the exactly one consumer that needs it:
    /// `authenticate_password`.
    #[cfg(feature = "transport-russh")]
    pub(crate) fn secret(&self) -> &str {
        &self.0
    }
}

impl std::fmt::Debug for Password {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "Password(***)")
    }
}

impl std::fmt::Display for Password {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "***")
    }
}

/// Result of a one-shot [`Connection::exec`]. A non-zero remote exit is
/// data, not an error: callers (and the error taxonomy in `failure.rs`) decide what
/// it means. `exit_code` is `None` when the process died to a signal.
#[derive(Debug)]
pub struct ExecOutput {
    pub exit_code: Option<i32>,
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
}

impl ExecOutput {
    pub fn success(&self) -> bool {
        self.exit_code == Some(0)
    }
}

/// A long-lived exec channel with streaming stdio (control mode).
///
/// Dropping an OpenSSH stream kills its child process through `kill_on_drop`.
/// Dropping a russh stream signals the pump task that feeds its channel-backed
/// halves. For streams made with [`Self::new`], the exit future must own the
/// cancellation guard to stop the command on drop.
///
/// In russh, a consumer that never drains gets the stream killed after
/// `STREAM_STALL_TIMEOUT`. This keeps per-channel congestion from stalling
/// the shared session loop and its keepalive timer.
pub struct ExecStream {
    stdin: Option<Box<dyn AsyncWrite + Unpin + Send>>,
    pub stdout: Box<dyn AsyncRead + Unpin + Send>,
    pub stderr: Box<dyn AsyncRead + Unpin + Send>,
    close: CloseStdin,
    waiter: Option<Waiter>,
    /// russh backend: an armed drop guard, which fires when the stream is
    /// dropped without an orderly `wait()`.
    #[cfg(feature = "transport-russh")]
    cancel: Option<Arc<StreamCancel>>,
}

/// How [`ExecStream::close_stdin`] delivers EOF.
enum CloseStdin {
    /// OpenSSH: dropping the pipe closes the fd, and that *is* the EOF
    /// (flushing alone never signals EOF on a pipe).
    ByDrop,
    /// `shutdown()` sends EOF, for a writer that dropping alone doesn't close:
    /// russh's sends `CHANNEL_EOF`, and a split stream's shuts its write half.
    /// The stream owns the shutdown task, and aborts it when dropped.
    ByShutdown(Option<tokio::task::AbortHandle>),
}

type ExitFuture = Pin<Box<dyn Future<Output = std::io::Result<Option<i32>>> + Send>>;

/// How [`ExecStream::wait`] learns the exit status.
enum Waiter {
    Future(ExitFuture),
    /// OpenSSH: wait on the child process.
    #[cfg(feature = "desktop-tools")]
    Child(tokio::process::Child),
    /// russh: the stream's pump task reports the channel's collected
    /// exit status here.
    #[cfg(feature = "transport-russh")]
    Channel(tokio::sync::oneshot::Receiver<Option<i32>>),
}

impl ExecStream {
    /// Construct a streaming command from owned I/O and a future for its exit status.
    ///
    /// By default, closing stdin drops the writer. Use [`Self::with_stdin_shutdown`]
    /// if your writer needs an explicit shutdown. The exit future should own any cancellation
    /// guard needed to stop the command when the stream or an unfinished
    /// [`wait()`](Self::wait) is dropped. Capture that guard before creating the
    /// future so cancellation also works if the future is never polled.
    pub fn new(
        stdin: Box<dyn AsyncWrite + Unpin + Send>,
        stdout: Box<dyn AsyncRead + Unpin + Send>,
        stderr: Box<dyn AsyncRead + Unpin + Send>,
        exit: impl Future<Output = std::io::Result<Option<i32>>> + Send + 'static,
    ) -> Self {
        Self {
            stdin: Some(stdin),
            stdout,
            stderr,
            close: CloseStdin::ByDrop,
            waiter: Some(Waiter::Future(Box::pin(exit))),
            #[cfg(feature = "transport-russh")]
            cancel: None,
        }
    }

    /// Send EOF by shutting down the writer, for example with a split duplex stream.
    ///
    /// Closing stdin with this option spawns the shutdown on the current Tokio runtime.
    /// Dropping the stream cancels it.
    pub fn with_stdin_shutdown(mut self) -> Self {
        if matches!(self.close, CloseStdin::ByDrop) {
            self.close = CloseStdin::ByShutdown(None);
        }
        self
    }

    #[cfg(feature = "desktop-tools")]
    pub(crate) fn from_child(
        stdin: tokio::process::ChildStdin,
        stdout: tokio::process::ChildStdout,
        stderr: tokio::process::ChildStderr,
        child: tokio::process::Child,
    ) -> Self {
        Self {
            stdin: Some(Box::new(stdin)),
            stdout: Box::new(stdout),
            stderr: Box::new(stderr),
            close: CloseStdin::ByDrop,
            waiter: Some(Waiter::Child(child)),
            #[cfg(feature = "transport-russh")]
            cancel: None,
        }
    }

    #[cfg(feature = "transport-russh")]
    pub(crate) fn from_channel(
        stdin: Box<dyn AsyncWrite + Unpin + Send>,
        stdout: Box<dyn AsyncRead + Unpin + Send>,
        stderr: Box<dyn AsyncRead + Unpin + Send>,
        exit: tokio::sync::oneshot::Receiver<Option<i32>>,
        cancel: Arc<StreamCancel>,
    ) -> Self {
        Self {
            stdin: Some(stdin),
            stdout,
            stderr,
            close: CloseStdin::ByShutdown(None),
            waiter: Some(Waiter::Channel(exit)),
            cancel: Some(cancel),
        }
    }

    /// The write side of the channel. Panics after [`close_stdin`].
    ///
    /// [`close_stdin`]: ExecStream::close_stdin
    pub fn stdin(&mut self) -> &mut (dyn AsyncWrite + Unpin + Send) {
        self.stdin.as_deref_mut().expect("stdin already closed")
    }

    /// Close the write side, delivering EOF to the remote command.
    pub fn close_stdin(&mut self) {
        let Some(mut stdin) = self.stdin.take() else {
            return;
        };
        let CloseStdin::ByShutdown(task) = &mut self.close else {
            return;
        };
        #[expect(
            clippy::disallowed_methods,
            reason = "the stream owns its stdin's shutdown: it keeps the task's abort handle and aborts it when dropped"
        )]
        let shutdown = tokio::spawn(async move {
            let _ = stdin.shutdown().await;
        });
        *task = Some(shutdown.abort_handle());
    }

    /// Wait for the channel to end and return its exit code
    /// (`None` = killed by signal). Closes stdin first. Orderly teardown
    /// disarms the russh drop guard. Dropping a pending wait has the same
    /// cancellation behavior as dropping the stream.
    pub async fn wait(mut self) -> std::io::Result<Option<i32>> {
        self.close_stdin();
        let Some(waiter) = self.waiter.take() else {
            return Err(std::io::Error::new(
                std::io::ErrorKind::BrokenPipe,
                "stream exit status already taken",
            ));
        };
        let result = match waiter {
            Waiter::Future(exit) => exit.await,
            #[cfg(feature = "desktop-tools")]
            Waiter::Child(mut child) => Ok(child.wait().await?.code()),
            #[cfg(feature = "transport-russh")]
            Waiter::Channel(exit) => exit.await.map_err(|_| {
                std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "channel ended without an exit status",
                )
            }),
        };
        #[cfg(feature = "transport-russh")]
        {
            self.cancel = None;
        }
        result
    }
}

/// Cancellation signal from a dropped [`ExecStream`] to its pump task
/// (russh backend). Dropping a stream is the kill path
/// (ARCHITECTURE.md, "Remote commands"): the pump observes this even when
/// the remote command is silent, whereas a write-failure can only be
/// observed when the remote *produces* output.
#[cfg(feature = "transport-russh")]
pub(crate) struct StreamCancel {
    fired: std::sync::atomic::AtomicBool,
    notify: tokio::sync::Notify,
}

#[cfg(feature = "transport-russh")]
impl StreamCancel {
    pub(crate) fn new() -> Arc<Self> {
        Arc::new(Self {
            fired: std::sync::atomic::AtomicBool::new(false),
            notify: tokio::sync::Notify::new(),
        })
    }

    fn fire(&self) {
        self.fired.store(true, std::sync::atomic::Ordering::SeqCst);
        // `notify_one` stores a permit when no one is waiting yet, so a
        // `cancelled()` polled just after `fire()` still completes, and no
        // wakeup is lost.
        self.notify.notify_one();
    }

    /// Resolves once the owning stream was dropped without `wait()`.
    pub(crate) async fn cancelled(&self) {
        while !self.fired.load(std::sync::atomic::Ordering::SeqCst) {
            self.notify.notified().await;
        }
    }
}

impl Drop for ExecStream {
    fn drop(&mut self) {
        if let CloseStdin::ByShutdown(Some(task)) = &self.close {
            task.abort();
        }
        #[cfg(feature = "transport-russh")]
        if let Some(cancel) = self.cancel.take() {
            cancel.fire();
        }
    }
}

/// Transport-level failure. `OpenSshTransport` produces only [`Io`]
/// (its ssh-level failures surface as exit-255 [`ExecOutput`] and are
/// classified by `failure.rs`); `RusshTransport` fails eagerly at
/// `connect()` with the typed variants below, which map onto the same
/// user-facing classes. Never match on message text: the variants are
/// the taxonomy.
///
/// [`Io`]: TransportError::Io
#[derive(Debug)]
pub enum TransportError {
    /// Local machinery failed (spawn ssh, wire stdio, local I/O).
    Io(std::io::Error),
    /// The host could not be reached at all (DNS, refused, timeout,
    /// reset). Maps to `RemoteFailure::Unreachable`.
    Unreachable {
        kind: UnreachableKind,
        source: std::io::Error,
    },
    /// No pin for this host key (`docs/security/host-keys-and-auth.md`,
    /// "Rules for every policy": promptable only under the Android and
    /// macOS TOFU policies; a typed error elsewhere).
    HostKeyUnknown {
        first_contact: Box<crate::hostkey::FirstContact>,
    },
    /// A pin exists and the presented key differs. Terminal.
    HostKeyMismatch {
        host: String,
        port: u16,
        algorithm: String,
        /// Fingerprints of the pinned keys that disagree.
        expected: Vec<String>,
        /// Fingerprint of the presented key.
        got: String,
        /// Which trust source held the disagreeing pin.
        source: crate::hostkey::TrustSource,
    },
    /// The presented key is explicitly revoked (`@revoked`). Terminal.
    HostKeyRevoked {
        host: String,
        port: u16,
        algorithm: String,
        fingerprint: String,
        /// Which trust source held the `@revoked` entry.
        source: crate::hostkey::TrustSource,
    },
    /// The trust source itself could not be read, so verification fails
    /// closed (`docs/security/host-keys-and-auth.md`, "Rules for every
    /// policy").
    HostKeySource(crate::hostkey::HostKeyError),
    /// The secret an auth method needs could not be read, so the chain
    /// stopped there rather than fall through to a method the host doesn't
    /// use (`docs/security/host-keys-and-auth.md`, "Authentication chain").
    CredentialUnavailable {
        method: AuthMethod,
        error: CredentialError,
    },
    /// Every method in the auth chain was rejected
    /// (`docs/security/host-keys-and-auth.md`, "Authentication chain").
    AuthFailed {
        /// The methods tried, in order (`docs/security/host-keys-and-auth.md`,
        /// "Authentication chain").
        methods_tried: Vec<AuthMethod>,
        /// Server auth banner, if any (carries the Tailscale check-mode
        /// URL on the `+password` path).
        banner: Option<String>,
    },
    /// Tailscale SSH check mode wants a browser reauth; URL extracted
    /// from the auth banner (parity with `failure.rs`'s `CheckReauth`).
    CheckReauth { url: String },
    /// No login user available: `Host.user` unset and neither `$USER`
    /// nor `$LOGNAME` is set.
    NoUser,
    /// The SSH session died after connecting (keepalive timeout, network
    /// failure, or server disconnect). Detection is bounded by the
    /// active client keepalives (`KEEPALIVE_INTERVAL`/`KEEPALIVE_TIMEOUT`
    /// in `russh::heartbeat`, worst case 45 s; fully hidden connections suspend
    /// probing and check immediately on resume); once dead, every
    /// `Connection` method fails fast with this variant instead of
    /// re-waiting the bound. Reconnect by building a *new* `Connection`
    /// from [`Transport::connect`]: the transport never auto-reconnects;
    /// policy belongs to callers. Surfaced on `Connection` methods, and by
    /// [`Transport::connect`] when the session dies during authentication
    /// without the server's DISCONNECT: an in-flight
    /// [`ExecStream`] just ends (readers close, `wait()` reports no status),
    /// and the control layer already treats stream end as its reconnect
    /// trigger.
    ConnectionDead,
    /// A backend failure without a more specific transport classification.
    Backend(Box<dyn std::error::Error + Send + Sync>),
}

/// Why a host could not be reached (best-effort map from `io::ErrorKind`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UnreachableKind {
    Dns,
    Refused,
    Timeout,
    Reset,
    NetworkUnreachable,
    Other,
}

/// One auth method attempted by the auth chain. Display matches the example
/// in `docs/security/host-keys-and-auth.md`, "Authentication chain":
/// `none, agent (3 identities)`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AuthMethod {
    /// Tailscale SSH authorizes by tailnet identity.
    None,
    /// ssh-agent via `SSH_AUTH_SOCK`; carries how many public-key
    /// identities were offered.
    Agent { identities: usize },
    /// The host's own key, imported into the app (Android); only when
    /// configured, never implicit `~/.ssh/id_*` scanning
    /// (`docs/security/host-keys-and-auth.md`, "Authentication chain").
    Key,
    /// The app's device key (Android), tried before any password so an
    /// installed key retires the password without a config change.
    DeviceKey,
    /// Password auth (Android password hosts). Display never carries the
    /// secret.
    Password,
}

impl std::fmt::Display for AuthMethod {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AuthMethod::None => write!(f, "none"),
            AuthMethod::Agent { identities } => write!(f, "agent ({identities} identities)"),
            AuthMethod::Key => write!(f, "imported key"),
            AuthMethod::DeviceKey => write!(f, "device key"),
            AuthMethod::Password => write!(f, "password"),
        }
    }
}

impl std::fmt::Display for TransportError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            TransportError::Io(e) => write!(f, "transport I/O error: {e}"),
            TransportError::Unreachable { kind, source } => {
                write!(f, "host unreachable ({kind:?}): {source}")
            }
            TransportError::HostKeyUnknown { first_contact } => write!(
                f,
                "no pinned host key for {}:{} ({} {}) — pin it first (ssh to the host once, or check tailnet membership)",
                first_contact.host,
                first_contact.port,
                first_contact.algorithm,
                first_contact.fingerprint_sha256
            ),
            TransportError::HostKeyMismatch {
                host,
                port,
                algorithm,
                expected,
                got,
                ..
            } => write!(
                f,
                "HOST KEY MISMATCH for {host}:{port} ({algorithm}): pinned {expected:?}, server presented {got} — possible interception; recovery is an explicit pin reset"
            ),
            TransportError::HostKeyRevoked {
                host,
                port,
                algorithm,
                fingerprint,
                ..
            } => {
                write!(
                    f,
                    "host key for {host}:{port} ({algorithm} {fingerprint}) is revoked (@revoked pin) — refusing to connect"
                )
            }
            TransportError::HostKeySource(e) => write!(f, "host key trust source failed: {e}"),
            TransportError::AuthFailed {
                methods_tried,
                banner,
            } => {
                let methods = methods_tried
                    .iter()
                    .map(ToString::to_string)
                    .collect::<Vec<_>>()
                    .join(", ");
                write!(f, "authentication failed; methods tried: {methods}")?;
                if let Some(banner) = banner {
                    write!(f, "; server banner: {}", banner.trim())?;
                }
                Ok(())
            }
            TransportError::CredentialUnavailable { method, error } => {
                write!(f, "the saved {method} can't be used: {error}")
            }
            TransportError::CheckReauth { url } => {
                write!(f, "Tailscale SSH requires re-authentication: {url}")
            }
            TransportError::NoUser => {
                write!(f, "no login user: set Host.user or $USER")
            }
            TransportError::ConnectionDead => write!(
                f,
                "SSH session died (keepalive timeout, network failure, or server disconnect) — reconnect with a new connection"
            ),
            TransportError::Backend(e) => write!(f, "transport backend error: {e}"),
        }
    }
}

impl std::error::Error for TransportError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            TransportError::Io(e) => Some(e),
            TransportError::Unreachable { source, .. } => Some(source),
            TransportError::HostKeySource(e) => Some(e),
            TransportError::Backend(e) => Some(e.as_ref()),
            _ => None,
        }
    }
}

impl From<std::io::Error> for TransportError {
    fn from(e: std::io::Error) -> Self {
        TransportError::Io(e)
    }
}

impl From<crate::hostkey::HostKeyError> for TransportError {
    fn from(e: crate::hostkey::HostKeyError) -> Self {
        TransportError::HostKeySource(e)
    }
}

/// Classify a connect-time I/O failure (russh path). Best effort: DNS
/// failure kinds vary by platform, so `NotFound` counts as DNS and
/// anything unrecognized stays `Other`; the caller's message still
/// carries the original error.
#[cfg(feature = "transport-russh")]
pub(crate) fn unreachable_from_io(e: std::io::Error) -> TransportError {
    use std::io::ErrorKind as K;
    let kind = match e.kind() {
        K::NotFound => UnreachableKind::Dns,
        K::ConnectionRefused => UnreachableKind::Refused,
        K::TimedOut => UnreachableKind::Timeout,
        K::ConnectionReset | K::ConnectionAborted => UnreachableKind::Reset,
        K::NetworkUnreachable | K::HostUnreachable => UnreachableKind::NetworkUnreachable,
        _ => UnreachableKind::Other,
    };
    TransportError::Unreachable { kind, source: e }
}

#[async_trait]
pub trait Transport: Send + Sync {
    /// One handle per host; handles are independent, so a caller can
    /// probe many hosts concurrently.
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError>;
}

/// Optional liveness controls for connections whose heartbeat follows session activity.
pub trait ConnectionActivity: Send + Sync {
    /// Register or update one owner's demand for active liveness checks.
    /// Tokens must be unique across all users of a pooled connection.
    fn set_activity(&self, owner: u64, active: bool);

    /// Release a registered owner's demand when its session actor ends.
    fn remove_activity(&self, owner: u64);
}

#[async_trait]
pub trait Connection: Send + Sync {
    /// Activity controls, when the transport provides them.
    /// A session acquires these once and keeps them for its lifetime.
    fn activity(&self) -> Option<&dyn ConnectionActivity> {
        None
    }

    /// One-shot command. `argv` is shell-quoted by the implementation.
    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError>;

    /// Long-lived exec channel with streaming stdio (control mode).
    /// `argv` is shell-quoted by the implementation.
    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError>;

    /// Stream whose owner explicitly manages liveness through [`ConnectionActivity::set_activity`].
    /// The caller must retain active demand through startup/command replies,
    /// and may then suspend it while its stream is deliberately idle.
    async fn open_managed_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        self.open_stream(argv).await
    }
}

/// POSIX single-quote an argument for a remote shell.
///
/// Inside single quotes every byte is literal except `'` itself, which
/// is spliced as `'\''`. The result is *always* quoted (an empty string
/// becomes `''`), because a conditional fast path is exactly where
/// quoting bugs live.
pub fn quote(arg: &str) -> String {
    let mut out = String::with_capacity(arg.len() + 2);
    out.push('\'');
    for ch in arg.chars() {
        if ch == '\'' {
            out.push_str("'\\''");
        } else {
            out.push(ch);
        }
    }
    out.push('\'');
    out
}

/// Quote a full argv into the single command string ssh sends to the
/// remote shell.
pub fn quote_argv(argv: &[String]) -> String {
    let mut out = String::new();
    for (i, arg) in argv.iter().enumerate() {
        if i > 0 {
            out.push(' ');
        }
        out.push_str(&quote(arg));
    }
    out
}

/// Where tmux is commonly installed outside a non-interactive SSH command's
/// PATH: macOS sshd gives only `/usr/bin:/bin:/usr/sbin:/sbin`, while
/// Homebrew (Apple silicon, then Intel), MacPorts, pkgsrc, Linuxbrew,
/// nix-darwin, Nix profiles and per-user installs live elsewhere. Expanded by
/// the remote `sh`.
pub const TMUX_FALLBACK_PATH: &str = "/opt/homebrew/bin:/usr/local/bin:/opt/local/bin:/opt/pkg/bin:\
/home/linuxbrew/.linuxbrew/bin:/run/current-system/sw/bin:/etc/profiles/per-user/$USER/bin:\
$HOME/.nix-profile/bin:/nix/var/nix/profiles/default/bin:$HOME/.local/bin";

/// The single command string ssh sends for `argv`. A `tmux` command runs
/// through `sh -c` with [`TMUX_FALLBACK_PATH`] appended to PATH, so a host
/// whose tmux is only on an interactive login PATH (a Mac with Homebrew)
/// still finds it, while a tmux already on PATH keeps priority. Every login
/// shell (POSIX shells, fish, csh) runs `sh -c '…'` the same way, so the
/// script itself can be POSIX. `exec` keeps stdio and the exit status tmux's.
pub fn remote_command(argv: &[String]) -> String {
    match argv.split_first() {
        Some((program, args)) if program == "tmux" => {
            let mut wrapped = vec![
                "sh".to_string(),
                "-c".to_string(),
                // An empty PATH gains no empty entry (the current directory).
                format!(
                    "PATH=\"${{PATH:+$PATH:}}{TMUX_FALLBACK_PATH}\"; export PATH; exec tmux \"$@\""
                ),
                "tmux".to_string(),
            ];
            wrapped.extend(args.iter().cloned());
            quote_argv(&wrapped)
        }
        _ => quote_argv(argv),
    }
}

#[cfg(test)]
mod tests {
    use super::{TMUX_FALLBACK_PATH, quote, quote_argv, remote_command};

    #[test]
    fn host_key_errors_name_the_host_and_say_what_to_do() {
        use super::TransportError;
        let unknown = TransportError::HostKeyUnknown {
            first_contact: Box::new(crate::hostkey::FirstContact {
                host: "alpha".into(),
                port: 22,
                algorithm: "ssh-ed25519".into(),
                fingerprint_sha256: "SHA256:abc".into(),
                public_key_openssh: String::new(),
                known_other_algorithms: Vec::new(),
            }),
        };
        assert_eq!(
            unknown.to_string(),
            "no pinned host key for alpha:22 (ssh-ed25519 SHA256:abc) — pin it first (ssh to the host once, or check tailnet membership)"
        );
        let mismatch = TransportError::HostKeyMismatch {
            host: "alpha".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            expected: vec!["SHA256:old".into()],
            got: "SHA256:new".into(),
            source: crate::hostkey::TrustSource::KnownHosts,
        };
        assert_eq!(
            mismatch.to_string(),
            "HOST KEY MISMATCH for alpha:22 (ssh-ed25519): pinned [\"SHA256:old\"], server presented SHA256:new — possible interception; recovery is an explicit pin reset"
        );
        let revoked = TransportError::HostKeyRevoked {
            host: "alpha".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            fingerprint: "SHA256:bad".into(),
            source: crate::hostkey::TrustSource::KnownHosts,
        };
        assert_eq!(
            revoked.to_string(),
            "host key for alpha:22 (ssh-ed25519 SHA256:bad) is revoked (@revoked pin) — refusing to connect"
        );
    }

    #[test]
    fn empty_string_is_quoted() {
        assert_eq!(quote(""), "''");
    }

    #[test]
    fn plain_word_is_still_quoted() {
        // No "looks safe" fast path.
        assert_eq!(quote("ls"), "'ls'");
    }

    #[test]
    fn single_quotes_are_spliced() {
        assert_eq!(quote("it's"), "'it'\\''s'");
        assert_eq!(quote("'"), "''\\'''");
        assert_eq!(quote("''"), "''\\'''\\'''");
    }

    #[test]
    fn shell_metacharacters_stay_literal() {
        for s in [
            "a b",
            "a\tb",
            "a\nb",
            "$HOME",
            "`id`",
            "a;b",
            "a|b",
            "a&&b",
            "*",
            "~",
            "!",
            "#x",
            "(sub)",
            "<in >out",
            "\\",
            "\\\\",
            "-n",
            "--",
            "x'; rm -rf ~; '",
        ] {
            let q = quote(s);
            assert!(q.starts_with('\'') && q.ends_with('\''), "{q}");
        }
    }

    #[test]
    fn tmux_commands_run_through_a_path_fallback_and_others_do_not() {
        let argv: Vec<String> = ["tmux", "-u", "list-sessions", "it's"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert_eq!(
            remote_command(&argv),
            format!(
                "'sh' '-c' 'PATH=\"${{PATH:+$PATH:}}{TMUX_FALLBACK_PATH}\"; export PATH; exec tmux \"$@\"' 'tmux' '-u' 'list-sessions' 'it'\\''s'"
            )
        );
        assert!(TMUX_FALLBACK_PATH.starts_with("/opt/homebrew/bin:/usr/local/bin:"));
        assert!(
            !TMUX_FALLBACK_PATH.contains('\''),
            "the script stays one single-quoted word"
        );
        let other = vec!["printf".to_string(), "%s".to_string()];
        assert_eq!(remote_command(&other), quote_argv(&other));
        assert_eq!(remote_command(&[]), "");
    }

    #[test]
    fn unicode_passes_through() {
        assert_eq!(quote("attaché"), "'attaché'");
        assert_eq!(quote("🦀"), "'🦀'");
    }

    #[test]
    fn canonical_weird_session_name() {
        // The session name live_openssh/transport_remote.rs's lifecycle test uses.
        assert_eq!(quote(r#"it's "weird" $HOME"#), r#"'it'\''s "weird" $HOME'"#);
    }

    #[test]
    fn argv_joins_with_single_spaces() {
        let argv: Vec<String> = ["tmux", "new-session", "-d", "-s", "a b"]
            .iter()
            .map(|s| s.to_string())
            .collect();
        assert_eq!(quote_argv(&argv), "'tmux' 'new-session' '-d' '-s' 'a b'");
        assert_eq!(quote_argv(&[]), "");
    }
}
