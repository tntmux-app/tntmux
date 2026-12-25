use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

use async_trait::async_trait;

use crate::control::frame::Event;
use crate::control::model::SessionClient;
use crate::transport::{Connection, ExecOutput, ExecStream, Host, Transport, TransportError};

use super::lifecycle::{LifecycleState, OperationPermit};

/// A capture's input modes reply: no mouse tracking, the cursor shown at the origin.
const MODES: &str = "0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t";

/// tmux replies to a capture with [`MODES`] followed by `content`.
pub(super) fn captured(content: &str) -> Vec<u8> {
    let content = if content.is_empty() {
        String::new()
    } else {
        format!("{content}\n")
    };
    format!("%begin 1 0 1\n{MODES}\n%end 1 0 1\n%begin 1 0 1\n{content}%end 1 0 1\n").into_bytes()
}

/// A model of session `$0` seeded as tmux answers a seed: `windows` (list-windows lines),
/// then each `(pane, window, content)` in the order the seed captures them.
pub(super) fn seeded_model(windows: &str, panes: &[(u64, u64, &str)]) -> SessionClient {
    let mut model = SessionClient::new(200);
    model.start_seed();
    let listed: Vec<String> = panes
        .iter()
        .map(|(pane, window, _)| format!("%{pane}\t@{window}\t\t"))
        .collect();
    let listed = listed.join("\n");
    let mut bodies = vec!["$0\t123\t100\t101\twork", windows, &listed, "", ""];
    for (_, _, content) in panes {
        bodies.extend([MODES, content]);
    }
    for body in bodies {
        model.handle_event(Event::Reply(crate::control::frame::Reply {
            time: 1,
            num: 0,
            flags: 1,
            body: body.lines().map(|line| line.as_bytes().to_vec()).collect(),
            error: false,
        }));
    }
    assert!(model.seed_complete());
    model
}

pub(super) struct FakeConnection;

#[async_trait]
impl Connection for FakeConnection {
    async fn exec(&self, _argv: &[String]) -> Result<ExecOutput, TransportError> {
        Ok(ExecOutput {
            exit_code: Some(0),
            stdout: Vec::new(),
            stderr: Vec::new(),
        })
    }

    async fn open_stream(&self, _argv: &[String]) -> Result<ExecStream, TransportError> {
        unreachable!("pool tests do not open streams")
    }
}

pub(super) struct CountingTransport {
    pub(super) connects: AtomicUsize,
}

#[async_trait]
impl Transport for CountingTransport {
    async fn connect(&self, _host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        self.connects.fetch_add(1, Ordering::SeqCst);
        tokio::task::yield_now().await;
        Ok(Arc::new(FakeConnection))
    }
}

pub(super) fn operation_permit() -> OperationPermit {
    let lifecycle = LifecycleState::new();
    lifecycle.active.store(1, Ordering::SeqCst);
    OperationPermit {
        lifecycle,
        epoch: 0,
    }
}

/// tmux's reply to a command that succeeds and prints nothing.
pub(super) const REPLY: &[u8] = b"%begin 1 0 1\n%end 1 0 1\n";

pub(super) struct TrackedConnection(pub(super) Arc<AtomicUsize>);

impl Drop for TrackedConnection {
    fn drop(&mut self) {
        self.0.fetch_add(1, Ordering::SeqCst);
    }
}

#[async_trait]
impl Connection for TrackedConnection {
    async fn exec(&self, _argv: &[String]) -> Result<ExecOutput, TransportError> {
        unreachable!("the stale actor connection is never used for one-shot exec")
    }

    async fn open_stream(&self, _argv: &[String]) -> Result<ExecStream, TransportError> {
        unreachable!("the real actor test supplies its already-open stream")
    }
}
