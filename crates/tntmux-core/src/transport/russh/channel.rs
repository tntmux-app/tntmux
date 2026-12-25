//! Exec and streaming channels over a pooled SSH connection.

use std::future::Future;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use russh::client::{Handle, Msg};
use russh::{ChannelMsg, ChannelReadHalf, ChannelWriteHalf};
use tokio::io::{AsyncWriteExt, duplex};
use tokio::sync::{oneshot, watch};
use tokio::task::JoinSet;

use super::handler::ClientHandler;
use super::handshake::SocketShutdown;
use super::heartbeat::{ActivityDemand, closed};
use crate::energy::EndCause;
use crate::transport::{
    Connection, ConnectionActivity, ExecOutput, ExecStream, StreamCancel, TransportError,
    remote_command,
};

/// Capacity of the stdout/stderr halves of a stream channel: 64 KiB,
/// OS-pipe parity. Bounds memory when the consumer stalls; backpressure
/// then propagates through the channel queue to the session window
/// (flow control's slow-consumer pattern relies on this). The stall escape
/// hatch is [`STREAM_STALL_TIMEOUT`].
pub(super) const STREAM_BUF: usize = 64 * 1024;

/// How long a stalled stream consumer may block the pump before the
/// stream is killed. russh runs ONE session loop for all
/// channels; when a channel's message queue fills, that loop blocks on
/// `chan.send`, blocking ping replies. A consumer that never drains
/// must not cause a healthy shared connection to time out.
/// Bounding the pump's blocked write keeps
/// the loop unblocked: on expiry the remote command is SIGKILLed and
/// the channel closed, and the control layer's stream-end path reseeds,
/// same as any stream death. 10 s of zero drain progress with a full
/// 64 KiB buffer is a wedged consumer, never a slow one (flow control
/// pauses the SERVER; the client keeps draining). Worst-case composite
/// detection (wedged consumer + dead peer) = 10 + 45 = 55 s, still
/// under the 60 s bound.
pub(super) const STREAM_STALL_TIMEOUT: Duration = Duration::from_secs(10);

/// The exec accumulator: folds channel messages into collected output
/// and decides termination. It is pure, so the classification rules are
/// unit-testable without a server (partial output plus a session
/// death must be proven deterministically, not staged and hoped). The
/// async read loop in `RusshConnection::exec` is a thin driver over it.
#[derive(Default)]
pub(super) struct ExecAccumulator {
    stdout: Vec<u8>,
    stderr: Vec<u8>,
    exit_code: Option<i32>,
    saw_close: bool,
}

/// What the driver does after one message.
pub(super) enum Feed {
    /// Keep collecting.
    Continue,
    /// Clean channel close: stop reading and finish.
    Stop,
    /// The server rejected the exec request itself.
    Rejected,
}

impl ExecAccumulator {
    /// Exit status can land before or after EOF; Eof, ExitStatus, and
    /// Close are collected independently; Close terminates the read.
    pub(super) fn feed(&mut self, msg: ChannelMsg) -> Feed {
        match msg {
            ChannelMsg::Data { data } => self.stdout.extend_from_slice(&data),
            ChannelMsg::ExtendedData { data, ext: 1 } => self.stderr.extend_from_slice(&data),
            ChannelMsg::ExitStatus { exit_status } => self.exit_code = Some(exit_status as i32),
            ChannelMsg::ExitSignal { .. } => self.exit_code = None,
            ChannelMsg::Failure => return Feed::Rejected,
            ChannelMsg::Close => {
                self.saw_close = true;
                return Feed::Stop;
            }
            _ => {} // Success, Eof, WindowAdjusted, future variants
        }
        Feed::Continue
    }

    /// The channel ended. A session death mid-exec ends the channel
    /// without Close: never hand back partial output dressed up as a
    /// signal death; classify it `ConnectionDead` when the session is
    /// gone.
    pub(super) fn finish(self, session_closed: bool) -> Result<ExecOutput, TransportError> {
        if !self.saw_close && session_closed {
            return Err(TransportError::ConnectionDead);
        }
        Ok(ExecOutput {
            exit_code: self.exit_code,
            stdout: self.stdout,
            stderr: self.stderr,
        })
    }
}

/// One pooled russh session and its single demand-gated heartbeat.
/// A liveness failure closes local operations/streams immediately, so
/// session queue backpressure cannot postpone typed `ConnectionDead`.
pub(super) struct RusshConnection {
    pub(super) handle: Arc<Handle<ClientHandler>>,
    pub(super) activity: Arc<ActivityDemand>,
    pub(super) closed: watch::Sender<bool>,
    pub(super) worker: tokio::task::JoinHandle<()>,
    pub(super) shutdown: Arc<SocketShutdown>,
    /// The streams' pumps. A pump outlives its stream to end the remote
    /// command, but not the connection: dropping the set aborts them.
    pub(super) pumps: Mutex<JoinSet<()>>,
}

impl Drop for RusshConnection {
    fn drop(&mut self) {
        // Before the socket closes, so the remote end it causes never wins.
        self.activity.stats.end(EndCause::LocalClose, String::new());
        self.shutdown.close();
        self.closed.send_replace(true);
        self.worker.abort();
    }
}

/// Map an operation failure to [`TransportError::ConnectionDead`] iff
/// the session run loop has ended (`closed`); otherwise keep the
/// original error. Free function so the rule is unit-testable without a
/// live `Handle`.
pub(super) fn classify_dead(closed: bool, err: TransportError) -> TransportError {
    if closed {
        TransportError::ConnectionDead
    } else {
        err
    }
}

impl RusshConnection {
    fn classify(&self, err: TransportError) -> TransportError {
        classify_dead(self.handle.is_closed() || *self.closed.borrow(), err)
    }

    /// Fast-fail guard at method entry: once the session is dead, later
    /// calls return `ConnectionDead` immediately rather than re-waiting
    /// the keepalive bound.
    fn check_alive(&self) -> Result<(), TransportError> {
        if self.handle.is_closed() || *self.closed.borrow() {
            Err(TransportError::ConnectionDead)
        } else {
            Ok(())
        }
    }

    /// Runs a stream's pump in the connection's task set, after reaping the
    /// pumps that ended, so the set holds only live ones.
    fn spawn_pump(&self, pump: impl Future<Output = ()> + Send + 'static) {
        let mut pumps = self.pumps.lock().expect("pump lock poisoned");
        while pumps.try_join_next().is_some() {}
        pumps.spawn(pump);
    }

    async fn while_alive<T>(
        &self,
        operation: impl Future<Output = Result<T, TransportError>>,
    ) -> Result<T, TransportError> {
        tokio::select! {
            biased;
            _ = closed(self.closed.subscribe()) => Err(TransportError::ConnectionDead),
            result = operation => result,
        }
    }
}

impl ConnectionActivity for RusshConnection {
    fn set_activity(&self, owner: u64, active: bool) {
        self.activity.set(owner, active);
    }

    fn remove_activity(&self, owner: u64) {
        self.activity.remove(owner);
    }
}

#[async_trait]
impl Connection for RusshConnection {
    fn activity(&self) -> Option<&dyn ConnectionActivity> {
        Some(self)
    }

    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        self.check_alive()?;
        let _activity = self.activity.temporary();
        self.while_alive(async {
            let mut channel = self
                .handle
                .channel_open_session()
                .await
                .map_err(|e| self.classify(e.into()))?;
            channel
                .exec(true, remote_command(argv))
                .await
                .map_err(|e| self.classify(e.into()))?;
            // No stdin: the remote command reads EOF immediately (matches
            // OpenSshTransport's `Stdio::null`).
            channel.eof().await.map_err(|e| self.classify(e.into()))?;
            let mut acc = ExecAccumulator::default();
            while let Some(msg) = channel.wait().await {
                match acc.feed(msg) {
                    Feed::Continue => {}
                    Feed::Stop => break,
                    Feed::Rejected => {
                        // The exec request itself was rejected.
                        return Err(
                            self.classify(TransportError::from(russh::Error::RequestDenied))
                        );
                    }
                }
            }
            acc.finish(self.handle.is_closed())
        })
        .await
    }

    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        self.start_stream(argv, false).await
    }

    async fn open_managed_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        self.start_stream(argv, true).await
    }
}

impl RusshConnection {
    async fn start_stream(
        &self,
        argv: &[String],
        managed: bool,
    ) -> Result<ExecStream, TransportError> {
        self.check_alive()?;
        let _activity = self.activity.temporary();
        self.while_alive(async {
            let channel = self
                .handle
                .channel_open_session()
                .await
                .map_err(|e| self.classify(e.into()))?;
            channel
                .exec(true, remote_command(argv))
                .await
                .map_err(|e| self.classify(e.into()))?;
            let (mut read, write) = channel.split();
            // Wait for the exec reply: window adjustments can precede it.
            // Failure = the server rejected the request, so fail typed
            // instead of handing back a stream that never produces
            // output.
            loop {
                match read.wait().await {
                    Some(ChannelMsg::Success) => break,
                    Some(ChannelMsg::Failure) => {
                        return Err(
                            self.classify(TransportError::from(russh::Error::RequestDenied))
                        );
                    }
                    Some(ChannelMsg::Close) | None => {
                        return Err(self.classify(TransportError::from(russh::Error::Disconnect)));
                    }
                    _ => {} // WindowAdjusted and friends
                }
            }
            let stdin = write.make_writer();
            let (out_tx, out_rx) = duplex(STREAM_BUF);
            let (err_tx, err_rx) = duplex(STREAM_BUF);
            let (exit_tx, exit_rx) = oneshot::channel();
            // Made here, so that it reports even when the connection aborts the
            // pump before its first poll.
            let exit = ExitReport {
                status: None,
                to: Some(exit_tx),
            };
            let cancel = StreamCancel::new();
            let stream_activity = (!managed).then(|| self.activity.temporary());
            let pump_cancel = Arc::clone(&cancel);
            let disconnected = self.closed.subscribe();
            self.spawn_pump(async move {
                let _activity = stream_activity;
                pump(read, write, out_tx, err_tx, exit, pump_cancel, disconnected).await;
            });
            Ok(ExecStream::from_channel(
                Box::new(stdin),
                Box::new(out_rx),
                Box::new(err_rx),
                exit_rx,
                cancel,
            ))
        })
        .await
    }
}

/// Forward one channel's server→client messages into the stream halves.
/// Always reports the last exit status seen (`None` when the command
/// died to a signal or the session ended first), even when the connection
/// aborts the pump.
///
/// Teardown discipline: dropping the `ExecStream` without `wait()`
/// fires `cancel`, and the pump closes the channel even when the remote
/// command is silent (a write-failure can only be observed when the
/// remote *produces* output, so output alone cannot be the kill path).
/// Server EOF merely ends the readers (exit status can still follow).
/// A consumer that stops draining for [`STREAM_STALL_TIMEOUT`] gets the
/// stream killed, since per-channel congestion must never stall the shared
/// session loop (including replies to the connection heartbeat).
async fn pump(
    mut read: ChannelReadHalf,
    write: ChannelWriteHalf<Msg>,
    out: tokio::io::DuplexStream,
    err: tokio::io::DuplexStream,
    exit: ExitReport,
    cancel: Arc<StreamCancel>,
    disconnected: watch::Receiver<bool>,
) {
    let disconnected = closed(disconnected);
    tokio::pin!(disconnected);
    let mut out = Some(out);
    let mut err = Some(err);
    // Bound after the halves, so it reports before they close.
    let mut exit = exit;
    let mut out_dead = false;
    let mut err_dead = false;
    loop {
        if out_dead && err_dead {
            kill_channel(read, &write).await;
            break;
        }
        tokio::select! {
            biased;
            _ = &mut disconnected => break,
            msg = read.wait() => {
                let Some(msg) = msg else { break; };
                match msg {
                    ChannelMsg::Data { data } => {
                        if let Some(w) = out.as_mut() {
                            match deliver(w, &data).await {
                                Deliver::Ok => {}
                                Deliver::ConsumerGone => {
                                    out = None;
                                    out_dead = true;
                                }
                                Deliver::Stalled => {
                                    crate::diagnostics::stream_stalled("stdout");
                                    kill_channel(read, &write).await;
                                    break;
                                }
                            }
                        }
                    }
                    ChannelMsg::ExtendedData { data, ext: 1 } => {
                        if let Some(w) = err.as_mut() {
                            match deliver(w, &data).await {
                                Deliver::Ok => {}
                                Deliver::ConsumerGone => {
                                    err = None;
                                    err_dead = true;
                                }
                                Deliver::Stalled => {
                                    crate::diagnostics::stream_stalled("stderr");
                                    kill_channel(read, &write).await;
                                    break;
                                }
                            }
                        }
                    }
                    ChannelMsg::ExitStatus { exit_status } => exit.status = Some(exit_status as i32),
                    ChannelMsg::ExitSignal { .. } => exit.status = None,
                    ChannelMsg::Eof => {
                        out = None;
                        err = None;
                    }
                    ChannelMsg::Close => break,
                    _ => {}
                }
            }
            _ = cancel.cancelled() => {
                // Stream dropped without wait(): the kill path.
                kill_channel(read, &write).await;
                break;
            }
        }
    }
}

/// A pump's report of the channel's exit status to its stream's `wait()`.
/// It reports when dropped, so a pump that the connection aborts reports too.
/// A pump that panics reports nothing, and `wait()` fails.
struct ExitReport {
    status: Option<i32>,
    to: Option<oneshot::Sender<Option<i32>>>,
}

impl Drop for ExitReport {
    fn drop(&mut self) {
        if std::thread::panicking() {
            return;
        }
        if let Some(to) = self.to.take() {
            let _ = to.send(self.status);
        }
    }
}

/// Delivery outcome for one channel payload.
enum Deliver {
    /// Written to the consumer half.
    Ok,
    /// The consumer half is gone: drop it and stop writing there.
    ConsumerGone,
    /// The consumer has not drained for `STREAM_STALL_TIMEOUT`: its
    /// backpressure is now stalling russh's shared session loop
    /// (ping replies included), so the stream must die to keep the
    /// connection's liveness.
    Stalled,
}

async fn deliver(w: &mut tokio::io::DuplexStream, data: &[u8]) -> Deliver {
    match tokio::time::timeout(STREAM_STALL_TIMEOUT, w.write_all(data)).await {
        Ok(Ok(())) => Deliver::Ok,
        Ok(Err(_)) => Deliver::ConsumerGone,
        Err(_) => Deliver::Stalled,
    }
}

/// Send `SIGKILL` to an abandoned or stalled stream's remote command,
/// then close the channel. A bare `CHANNEL_CLOSE` only makes sshd close
/// its pipes. A silent non-pty command (a `sleep` that never does I/O)
/// survives that, so the kill path must signal explicitly.
///
/// OpenSSH can acknowledge exec before the child has established its
/// process group: an immediate signal then fails with ESRCH. Closing at
/// that point strands a silent command and consumes a MaxSessions slot.
/// Keep draining (discarding output) while retrying the signal until the
/// peer closes, with a bounded fallback for unresponsive peers.
///
/// The drain MUST run concurrently with signal sends: both the channel
/// and global session queues are bounded, so retaining an undrained read
/// half while awaiting `signal` can deadlock the shared session loop.
async fn kill_channel(mut read: ChannelReadHalf, write: &ChannelWriteHalf<Msg>) {
    let drain = async {
        while let Some(msg) = read.wait().await {
            if matches!(msg, ChannelMsg::Close) {
                break;
            }
        }
    };
    let signal = async {
        loop {
            if write.signal(russh::Sig::KILL).await.is_err() {
                break;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    };
    let _ = tokio::time::timeout(Duration::from_secs(2), async {
        tokio::select! {
            _ = drain => {}
            _ = signal => {}
        }
    })
    .await;
    // Release the read queue before the final send even on timeout.
    drop(read);
    let _ = write.close().await;
}
