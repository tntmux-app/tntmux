use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

use async_trait::async_trait;

use crate::energy::EnergyStats;
use crate::transport::{Connection, Host, Transport, TransportError};

use super::fixtures_tests::{CountingTransport, FakeConnection, operation_permit};
use super::pool::ConnectionPool;

fn counting_pool() -> (Arc<ConnectionPool>, Arc<CountingTransport>) {
    let transport = Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    });
    let pool = Arc::new(ConnectionPool::new(transport.clone(), EnergyStats::new()));
    (pool, transport)
}

#[tokio::test]
async fn connection_pool_single_flights_and_keys_full_host_identity() {
    let (pool, transport) = counting_pool();
    let permit = operation_permit();
    let host = Host {
        name: "host".into(),
        port: Some(22),
        user: Some("one".into()),
        key_id: Some("key".into()),
        allow_device_key: false,
        password_id: None,
        identity_agent: None,
    };
    let (first, second, third) = tokio::join!(
        pool.get(&host, &permit),
        pool.get(&host, &permit),
        pool.get(&host, &permit)
    );
    let first = first.unwrap();
    assert!(Arc::ptr_eq(&first, &second.unwrap()));
    assert!(Arc::ptr_eq(&first, &third.unwrap()));
    assert_eq!(transport.connects.load(Ordering::SeqCst), 1);

    let mut permitted = host.clone();
    permitted.allow_device_key = true;
    let keyed = pool.get(&permitted, &permit).await.unwrap();
    assert!(!Arc::ptr_eq(&first, &keyed));

    let mut custom_agent = host.clone();
    custom_agent.identity_agent = Some("/tmp/agent.sock".into());
    let agent_conn = pool.get(&custom_agent, &permit).await.unwrap();
    assert!(!Arc::ptr_eq(&first, &agent_conn));
    assert!(Arc::ptr_eq(
        &keyed,
        &pool.get(&permitted, &permit).await.unwrap()
    ));
    // Two saved hosts at one address keep their own passwords' connections.
    let mut saved = host.clone();
    saved.password_id = Some("host-1".into());
    let first_saved = pool.get(&saved, &permit).await.unwrap();
    saved.password_id = Some("host-2".into());
    assert!(!Arc::ptr_eq(
        &first_saved,
        &pool.get(&saved, &permit).await.unwrap()
    ));
    assert_eq!(transport.connects.load(Ordering::SeqCst), 5);

    let mut other_user = host.clone();
    other_user.user = Some("two".into());
    let other = pool.get(&other_user, &permit).await.unwrap();
    assert!(!Arc::ptr_eq(&first, &other));
    assert_eq!(transport.connects.load(Ordering::SeqCst), 6);

    // Another of the app's keys is another connection.
    let mut other_key = host.clone();
    other_key.key_id = Some("other-key".into());
    let other = pool.get(&other_key, &permit).await.unwrap();
    assert!(!Arc::ptr_eq(&first, &other));
    assert_eq!(transport.connects.load(Ordering::SeqCst), 7);
}

#[tokio::test]
async fn connection_pool_invalidates_only_the_failed_instance() {
    let (pool, transport) = counting_pool();
    let permit = operation_permit();
    let host = Host {
        name: "host".into(),
        ..Host::default()
    };
    let first = pool.get(&host, &permit).await.unwrap();
    let unrelated: Arc<dyn Connection> = Arc::new(FakeConnection);
    pool.invalidate_if_same(&host, &unrelated).await;
    assert!(Arc::ptr_eq(
        &first,
        &pool.get(&host, &permit).await.unwrap()
    ));

    pool.invalidate_if_same(&host, &first).await;
    let replacement = pool.get(&host, &permit).await.unwrap();
    assert!(!Arc::ptr_eq(&first, &replacement));
    assert_eq!(transport.connects.load(Ordering::SeqCst), 2);
}

#[tokio::test]
async fn connection_pool_counts_failed_connects_for_energy() {
    struct Refusing;
    #[async_trait]
    impl Transport for Refusing {
        async fn connect(&self, _host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
            Err(TransportError::NoUser)
        }
    }
    let energy = EnergyStats::new();
    let pool = ConnectionPool::new(Arc::new(Refusing), Arc::clone(&energy));
    let host = Host {
        name: "host".into(),
        ..Host::default()
    };
    assert!(pool.get(&host, &operation_permit()).await.is_err());
    let snapshot = energy.snapshot(b"salt");
    assert_eq!(snapshot.hosts[0].connect_failures, vec![("auth", 1)]);
    assert_eq!(snapshot.ends[0].cause, "connect-failed");
}

#[tokio::test]
async fn connection_pool_single_flights_tmux_version_check_and_evicts_dead_connection() {
    use crate::client::CoreError;
    use crate::failure::RemoteFailure;
    use crate::transport::{ExecOutput, ExecStream};

    struct VersionConn {
        checks: Arc<AtomicUsize>,
        responses:
            Arc<std::sync::Mutex<std::collections::VecDeque<Result<ExecOutput, TransportError>>>>,
    }
    #[async_trait]
    impl Connection for VersionConn {
        async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
            assert_eq!(argv, ["tmux", "-V"]);
            self.checks.fetch_add(1, Ordering::SeqCst);
            tokio::task::yield_now().await;
            self.responses.lock().unwrap().pop_front().unwrap()
        }
        async fn open_stream(&self, _argv: &[String]) -> Result<ExecStream, TransportError> {
            unreachable!()
        }
    }
    struct VersionTransport {
        connects: Arc<AtomicUsize>,
        checks: Arc<AtomicUsize>,
        responses:
            Arc<std::sync::Mutex<std::collections::VecDeque<Result<ExecOutput, TransportError>>>>,
    }
    #[async_trait]
    impl Transport for VersionTransport {
        async fn connect(&self, _host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
            self.connects.fetch_add(1, Ordering::SeqCst);
            Ok(Arc::new(VersionConn {
                checks: Arc::clone(&self.checks),
                responses: Arc::clone(&self.responses),
            }))
        }
    }

    let ok = |stdout: &str| {
        Ok(ExecOutput {
            exit_code: Some(0),
            stdout: stdout.as_bytes().to_vec(),
            stderr: Vec::new(),
        })
    };
    let connects = Arc::new(AtomicUsize::new(0));
    let checks = Arc::new(AtomicUsize::new(0));
    let responses = Arc::new(std::sync::Mutex::new(std::collections::VecDeque::from([
        // 1) Old version: fails, never cached, keeps SSH connection alive for retry.
        ok("tmux 3.1c\n"),
        // 2) Transient non-ConnectionDead I/O error: keeps live connection pooled, never cached.
        Err(TransportError::Io(std::io::Error::new(
            std::io::ErrorKind::TimedOut,
            "timeout",
        ))),
        // 3) Connection drops during retry: evicted from pool.
        Err(TransportError::ConnectionDead),
        // 4) Reconnects and succeeds on tmux 3.2a: single-flighted across concurrent callers.
        ok("tmux 3.2a\n"),
    ])));
    let pool = ConnectionPool::new(
        Arc::new(VersionTransport {
            connects: Arc::clone(&connects),
            checks: Arc::clone(&checks),
            responses,
        }),
        EnergyStats::new(),
    );
    let permit = operation_permit();
    let host = Host {
        name: "host".into(),
        ..Host::default()
    };

    let err = pool.get_for_tmux(&host, &permit).await.err().unwrap();
    assert!(matches!(
        err,
        CoreError::Remote {
            failure: RemoteFailure::TmuxTooOld { found: Some(ref v) },
            ..
        } if v == "3.1"
    ));
    assert_eq!(connects.load(Ordering::SeqCst), 1);
    assert_eq!(checks.load(Ordering::SeqCst), 1);

    let err = pool.get_for_tmux(&host, &permit).await.err().unwrap();
    assert!(matches!(err, CoreError::Transport(TransportError::Io(_))));
    assert_eq!(
        connects.load(Ordering::SeqCst),
        1,
        "transient I/O error keeps pooled connection"
    );

    let err = pool.get_for_tmux(&host, &permit).await.err().unwrap();
    assert!(matches!(
        err,
        CoreError::Transport(TransportError::ConnectionDead)
    ));
    assert_eq!(
        connects.load(Ordering::SeqCst),
        1,
        "reused connection before eviction"
    );

    let (first, second) = tokio::join!(
        pool.get_for_tmux(&host, &permit),
        pool.get_for_tmux(&host, &permit)
    );
    assert!(Arc::ptr_eq(&first.unwrap(), &second.unwrap()));
    assert_eq!(
        connects.load(Ordering::SeqCst),
        2,
        "reconnected after ConnectionDead"
    );
    assert_eq!(
        checks.load(Ordering::SeqCst),
        4,
        "only one tmux -V on the new connection"
    );
}
