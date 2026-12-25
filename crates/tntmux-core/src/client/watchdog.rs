//! Detects control streams that go silent while a reply is due.

use std::pin::Pin;
use std::time::Duration;

use tokio::io::AsyncReadExt;

/// How long a command may await its reply while the control stream says nothing, before
/// [`ReplyWatchdog`] ends the session as wedged. A live host answers within milliseconds
/// plus a round trip (a backlog still arriving is not silence). Well under
/// [`super::REQUEST_TIMEOUT`], so a request waiting on a wedged stream fails retryable before it
/// would time out.
pub(super) const REPLY_OVERDUE: Duration = Duration::from_secs(20);

/// Finds a control stream wedged with a command awaiting its reply, so the session reattaches
/// when a reply is long overdue. On tmux 3.2a–3.6 output stranded in
/// the client's write queue holds back every later line for good, replies included,
/// and the SSH connection stays healthy, so nothing else notices. tmux writes
/// every line in order, so a stream still delivering is only slow (a backlog draining over
/// a slow link): just [`REPLY_OVERDUE`] of silence counts. Unarmed, it has no timer.
pub(super) struct ReplyWatchdog {
    /// While a command awaits its reply: since when, and the deadline's timer.
    armed: Option<(tokio::time::Instant, Pin<Box<tokio::time::Sleep>>)>,
    /// When the stream last delivered anything.
    heard: tokio::time::Instant,
}

impl ReplyWatchdog {
    pub(super) fn new() -> Self {
        Self {
            armed: None,
            heard: tokio::time::Instant::now(),
        }
    }

    /// Arms on the first command awaiting its reply; disarms once none does.
    pub(super) fn track(&mut self, in_flight: usize) {
        if in_flight == 0 {
            self.armed = None;
        } else if self.armed.is_none() {
            let now = tokio::time::Instant::now();
            let sleep = Box::pin(tokio::time::sleep_until(now + REPLY_OVERDUE));
            self.armed = Some((now, sleep));
        }
    }

    pub(super) fn heard(&mut self) {
        self.heard = tokio::time::Instant::now();
    }

    /// Milliseconds the stream has been silent since the later of arming or the last read.
    pub(super) fn overdue_ms(&self) -> u64 {
        let Some((since, _)) = self.armed.as_ref() else {
            return 0;
        };
        let baseline = (*since).max(self.heard);
        tokio::time::Instant::now()
            .saturating_duration_since(baseline)
            .as_millis()
            .min(u64::MAX as u128) as u64
    }

    /// Completes once the stream has been silent for [`REPLY_OVERDUE`] with a reply due;
    /// pending while nothing awaits one. Only [`read_or_wedged`] polls it.
    async fn wedged(&mut self) {
        let Some((since, sleep)) = self.armed.as_mut() else {
            return std::future::pending().await;
        };
        loop {
            sleep.as_mut().await;
            let due = (*since).max(self.heard) + REPLY_OVERDUE;
            if due <= tokio::time::Instant::now() {
                return;
            }
            sleep.as_mut().reset(due);
        }
    }
}

/// The control stream's next read, or `None` once the watchdog finds it wedged. The read is
/// polled first, every time: the deadline can pass while the actor is busy elsewhere (a long
/// paste written over a slow link, then the next), and whatever arrived meanwhile must be
/// read before the stream counts as silent. Only this pair is ordered; the actor's other
/// branches keep their fair turns.
pub(super) async fn read_or_wedged<R: tokio::io::AsyncRead + Unpin + ?Sized>(
    stdout: &mut R,
    buf: &mut [u8],
    watchdog: &mut ReplyWatchdog,
) -> Option<std::io::Result<usize>> {
    tokio::select! {
        biased;
        read = stdout.read(buf) => Some(read),
        () = watchdog.wedged() => None,
    }
}
