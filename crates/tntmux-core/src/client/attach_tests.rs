use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::sync::Mutex as AsyncMutex;

use crate::control::frame::SessionId;
use crate::control::model::PaneCommand;
use crate::ops;
use crate::transport::{Connection, ExecOutput, ExecStream, Host, TransportError};

use super::attach::{validate_target, write_commands};
use super::error::CoreError;
use super::fixtures_tests::CountingTransport;
use super::{CoreClient, lock};

#[tokio::test(start_paused = true)]
async fn command_writes_end_with_a_newline_and_keep_the_io_cause() {
    let (stdin, mut peer) = tokio::io::duplex(32);
    let mut stream = ExecStream::new(
        Box::new(stdin),
        Box::new(tokio::io::empty()),
        Box::new(tokio::io::empty()),
        async { Ok(Some(0)) },
    );
    write_commands(&mut stream, vec!["list-panes".into()])
        .await
        .unwrap();
    let mut received = [0; b"list-panes\n".len()];
    tokio::time::timeout(Duration::from_secs(1), peer.read_exact(&mut received))
        .await
        .expect("control command was not terminated")
        .unwrap();
    assert_eq!(&received, b"list-panes\n");
    drop(peer);
    let error = write_commands(&mut stream, vec!["list-panes".into()])
        .await
        .unwrap_err();
    assert!(matches!(
        error,
        CoreError::TransportLost(Some(source)) if source.kind() == std::io::ErrorKind::BrokenPipe
    ));
}

#[test]
fn checked_targets_reject_missing_or_reused_generations_and_wrong_ids() {
    let expected = ops::SessionIdentity {
        server_pid: 123,
        server_started: 100,
        session_created: 101,
    };
    assert!(validate_target(Some(expected), SessionId(0), SessionId(0), Some(expected)).is_ok());
    for actual in [
        None,
        Some(ops::SessionIdentity {
            server_pid: 124,
            ..expected
        }),
        Some(ops::SessionIdentity {
            server_started: 99,
            ..expected
        }),
        Some(ops::SessionIdentity {
            session_created: 99,
            ..expected
        }),
    ] {
        assert!(matches!(
            validate_target(Some(expected), SessionId(0), SessionId(0), actual),
            Err(CoreError::TargetChanged)
        ));
    }
    assert!(matches!(
        validate_target(Some(expected), SessionId(0), SessionId(1), Some(expected)),
        Err(CoreError::TargetChanged)
    ));
    assert!(
        validate_target(None, SessionId(0), SessionId(1), None).is_ok(),
        "without an expected identity, any session passes"
    );
}

struct CheckedConnection {
    listing_pid: AtomicU64,
    seed_pid: u64,
    opens: AtomicUsize,
    peers: Mutex<Vec<tokio::io::DuplexStream>>,
}

#[async_trait]
impl Connection for CheckedConnection {
    async fn exec(&self, _argv: &[String]) -> Result<ExecOutput, TransportError> {
        Ok(ExecOutput {
            exit_code: Some(0),
            stderr: Vec::new(),
            stdout: format!(
                "$0\t1\t0\t101\t{}\t100\twork\n",
                self.listing_pid.load(Ordering::SeqCst)
            )
            .into_bytes(),
        })
    }
    async fn open_stream(&self, _argv: &[String]) -> Result<ExecStream, TransportError> {
        self.opens.fetch_add(1, Ordering::SeqCst);
        let layout = "80x24,0,0,0";
        let layout = format!(
            "{:04x},{layout}",
            crate::control::layout::layout_checksum(layout)
        );
        let window = format!("@0\t0\t1\t{layout}\t{layout}\tmain");
        let identity = format!("$0\t{}\t100\t101\twork", self.seed_pid);
        let mut wire = Vec::new();
        for body in [
            "", // attach-session
            &identity,
            &window,
            "%0\t@0\t0 bash\tshell café",
            "",                                   // pane-title subscription acknowledgement
            "",                                   // pane-command subscription acknowledgement
            "0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t", // mouse flags, cursor x/y/visible, keypad, bracketed paste, cursor style
            "retained content",
        ] {
            wire.extend_from_slice(format!("%begin 1 0 1\n{body}\n%end 1 0 1\n").as_bytes());
        }
        let (stdout, mut peer) = tokio::io::duplex(16384);
        peer.write_all(&wire).await.unwrap();
        lock(&self.peers).push(peer); // keep the validated actor live for reuse
        Ok(ExecStream::new(
            Box::new(tokio::io::sink()),
            Box::new(stdout),
            Box::new(tokio::io::empty()),
            std::future::ready(Ok(None)),
        ))
    }
}

#[tokio::test]
async fn checked_open_rejects_listing_seed_and_reused_actor_generation_changes() {
    let expected = ops::SessionIdentity {
        server_pid: 123,
        server_started: 100,
        session_created: 101,
    };
    for (listing_pid, seed_pid) in [(124, 123), (123, 124), (123, 123)] {
        let client = CoreClient::new(Arc::new(CountingTransport {
            connects: AtomicUsize::new(0),
        }));
        let host = Host::default();
        let connection = Arc::new(CheckedConnection {
            listing_pid: AtomicU64::new(listing_pid),
            seed_pid,
            opens: AtomicUsize::new(0),
            peers: Mutex::new(Vec::new()),
        });
        lock(&client.inner.connections.entries).insert(
            host.clone(),
            Arc::new(AsyncMutex::new(Some(
                super::pool::PooledConnection::checked(connection.clone()),
            ))),
        );
        let result = client
            .open_session(host.clone(), "$0", None, Some(expected))
            .await;
        if listing_pid != 123 || seed_pid != 123 {
            assert!(matches!(result, Err(CoreError::TargetChanged)));
            assert_eq!(
                connection.opens.load(Ordering::SeqCst),
                usize::from(listing_pid == 123)
            );
            assert!(lock(&client.inner.actors).is_empty());
            assert!(lock(&client.inner.sessions).is_empty());
        } else {
            let (first, _events) = result.unwrap();
            let (second, _events) = client
                .open_session(host.clone(), "$0", None, Some(expected))
                .await
                .unwrap();
            assert_eq!(first.snapshot().await.unwrap().identity, Some(expected));
            let pane = &first.snapshot().await.unwrap().windows[0].panes[0];
            assert_eq!(pane.title, "shell café".as_bytes());
            assert_eq!(
                pane.command,
                Some(PaneCommand {
                    command: "bash".into(),
                    in_mode: false,
                    mode: None,
                })
            );
            assert_eq!(connection.opens.load(Ordering::SeqCst), 1);
            second.detach();
            connection.listing_pid.store(124, Ordering::SeqCst);
            assert!(matches!(
                client
                    .open_session(
                        host,
                        "$0",
                        None,
                        Some(ops::SessionIdentity {
                            server_pid: 124,
                            ..expected
                        })
                    )
                    .await,
                Err(CoreError::TargetChanged)
            ));
            assert_eq!(connection.opens.load(Ordering::SeqCst), 1);
            assert_eq!(first.snapshot().await.unwrap().identity, Some(expected));
            first.detach();
        }
        client.suspend().await.unwrap();
    }
}
