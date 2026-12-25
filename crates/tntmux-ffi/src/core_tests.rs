use std::sync::{Arc, Mutex};
use std::time::Duration;

use tntmux_core::client::CoreError;
use tntmux_core::energy;
use tntmux_core::failure::Deadline;
use tntmux_core::hostkey::KnownHostsVerifier;
use tntmux_core::transport::SignInPrompts;
use tntmux_core::transport::{Host, RusshTransport, TransportError};

use crate::core::energy_wired;
use crate::{
    CoreConfig, EnergyFailureCount, EnergySnapshot, HostConfig, HostKeyFirstContact, RetryClass,
    SignInListener, TntmuxCore, TntmuxError,
};

struct TaskDrop(Option<std::sync::mpsc::SyncSender<()>>);

impl Drop for TaskDrop {
    fn drop(&mut self) {
        if let Some(dropped) = self.0.take() {
            let _ = dropped.send(());
        }
    }
}

#[test]
fn sign_in_listener_receives_transport_prompts_and_is_shielded() {
    struct Recorded(Mutex<Vec<String>>);
    impl SignInListener for Recorded {
        fn on_sign_in_required(
            &self,
            wait: u64,
            host: String,
            port: u16,
            user: String,
            url: String,
        ) {
            self.0
                .lock()
                .unwrap()
                .push(format!("required {wait} {user}@{host}:{port} {url}"));
        }
        fn on_sign_in_finished(&self, wait: u64) {
            self.0.lock().unwrap().push(format!("finished {wait}"));
        }
    }
    struct Broken;
    impl SignInListener for Broken {
        fn on_sign_in_required(&self, _: u64, _: String, _: u16, _: String, _: String) {
            panic!("listener bug");
        }
        fn on_sign_in_finished(&self, _: u64) {
            panic!("listener bug");
        }
    }
    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    // Before the app sets a listener, prompts are dropped.
    core.sign_in
        .required(1, "devbox", 22, "dev", "https://login.tailscale.com/a/0");
    let recorded = Arc::new(Recorded(Mutex::new(Vec::new())));
    core.set_sign_in_listener(recorded.clone());
    core.sign_in
        .required(2, "devbox", 22, "dev", "https://login.tailscale.com/a/1");
    core.sign_in.finished(2);
    assert_eq!(
        *recorded.0.lock().unwrap(),
        vec![
            "required 2 dev@devbox:22 https://login.tailscale.com/a/1".to_string(),
            "finished 2".to_string(),
        ]
    );
    // A failing listener never takes the transport down with it.
    core.set_sign_in_listener(Arc::new(Broken));
    core.sign_in
        .required(3, "devbox", 22, "dev", "https://login.tailscale.com/a/2");
    core.sign_in.finished(3);
    assert_eq!(recorded.0.lock().unwrap().len(), 2);
}

#[test]
fn energy_snapshot_is_wired_to_the_transport_counters_and_names_no_host() {
    let energy = energy::EnergyStats::new();
    let (transport, client) = energy_wired(
        RusshTransport::new(Arc::new(KnownHostsVerifier::new(Vec::new()))),
        &energy,
    );
    assert!(Arc::ptr_eq(transport.energy(), &energy) && Arc::ptr_eq(client.energy(), &energy));
    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    assert!(Arc::ptr_eq(core.client.energy(), &core.energy));
    let empty = core.energy_snapshot(b"salt".to_vec());
    assert!(empty.hosts.is_empty() && empty.notifications.is_empty() && empty.ends.is_empty());
    assert_eq!(empty.dormant_hours.len(), 24);

    let stats = energy::EnergyStats::new();
    let host = Host {
        name: "private-mac.tailnet".into(),
        user: Some("someone".into()),
        ..Host::default()
    };
    let slot = stats.slot(&host);
    let mut tally = tntmux_core::control::frame::LineTally::default();
    tally.lines[tntmux_core::control::frame::NotificationKind::SessionsChanged as usize] = 1;
    tally.bytes[tntmux_core::control::frame::NotificationKind::SessionsChanged as usize] = 18;
    stats.lines(slot, true, &tally);
    stats.connect_failed(&host, &TransportError::NoUser);
    let connection = stats.connection(&host);
    connection.established();
    connection.probe_started(energy::ProbeKind::Quiet, true);
    connection.probe_answered(std::time::Duration::from_millis(10));
    let snapshot = EnergySnapshot::from(stats.snapshot(b"salt"));
    let text = format!("{snapshot:?}");
    assert!(
        !text.contains("private-mac") && !text.contains("someone"),
        "{text}"
    );
    let hash = energy::host_hash(b"salt", "someone@private-mac.tailnet:22");
    let host = &snapshot.hosts[0];
    assert_eq!(host.host, hash);
    assert_eq!(host.kinds[0].kind, "sessions-changed");
    assert_eq!(host.kinds[0].dormant_lines, 1);
    assert_eq!((host.quiet_probes, host.probe_rtt_buckets[0]), (1, 1));
    assert_eq!(
        host.connect_failures,
        vec![EnergyFailureCount {
            kind: "auth".into(),
            count: 1
        }]
    );
    assert_eq!(snapshot.notifications[0].host, hash);
    assert_eq!(snapshot.notifications[0].kind, "sessions-changed");
    assert_eq!(snapshot.ends[0].cause, "connect-failed");
    assert_eq!(snapshot.ends[0].detail, "auth");
    connection.end(energy::EndCause::LocalClose, String::new());
    let snapshot = EnergySnapshot::from(stats.snapshot(b"salt"));
    assert_eq!(snapshot.ends[1].cause, "local-close");
    assert!(snapshot.ends[0].seq < snapshot.ends[1].seq);
    assert_ne!(snapshot.instance, 0);
}

#[test]
fn refused_connection_is_a_typed_connect_error() {
    let listener = std::net::TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).unwrap();
    let port = listener.local_addr().unwrap().port();
    drop(listener);

    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    let error = core
        .list_sessions(
            HostConfig {
                name: std::net::Ipv4Addr::LOCALHOST.to_string(),
                port: Some(port),
                user: Some("tntmux".into()),
                key_id: None,
                allow_device_key: false,
                password_id: None,
            },
            String::new(),
        )
        .unwrap_err();
    assert!(matches!(
        error,
        TntmuxError::Connect {
            retry: RetryClass::Transient
        }
    ));
    core.shutdown();
}

#[test]
fn ffi_pin_store_validates_lists_and_removes_exact_pin() {
    const KEY: &str =
        "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIK3d1SApUPJJTU5tdwrZVQZtZZbJYxJ57w9zZcU29GZO";
    let directory = std::env::temp_dir().join(format!(
        "tntmux-ffi-pin-{}-{:?}",
        std::process::id(),
        std::thread::current().id()
    ));
    std::fs::create_dir_all(&directory).unwrap();
    let path = directory.join("host_pins");
    let key = tntmux_core::hostkey::HostKey::from_openssh(KEY).unwrap();
    let core = TntmuxCore::new(CoreConfig {
        known_hosts_files: Vec::new(),
        host_pins_file: Some(path.display().to_string()),
    })
    .unwrap();
    let contact = HostKeyFirstContact {
        host: "Example.COM.".into(),
        port: 2222,
        algorithm: key.algorithm(),
        fingerprint_sha256: key.fingerprint_sha256(),
        public_key_openssh: key.to_openssh().unwrap(),
        known_other_algorithms: Vec::new(),
    };
    let mut pattern = contact.clone();
    pattern.host = "*.example.com".into();
    assert!(matches!(
        core.accept_host_key(pattern, "2026-07-20".into()),
        Err(TntmuxError::PinStore { .. })
    ));
    assert!(!path.exists());
    assert!(
        core.accept_host_key(contact.clone(), "2026-07-20".into())
            .unwrap()
    );
    assert!(!core.accept_host_key(contact, "2026-07-20".into()).unwrap());
    let pins = core.list_host_pins("example.com".into(), 2222).unwrap();
    assert_eq!(pins.len(), 1);
    core.remove_host_pin(pins[0].clone()).unwrap();
    assert!(
        core.list_host_pins("example.com".into(), 2222)
            .unwrap()
            .is_empty()
    );
    core.shutdown();
    std::fs::remove_dir_all(directory).unwrap();
}

#[test]
fn terminal_shutdown_cancels_runtime_after_graceful_entry_is_rejected() {
    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    let client = core.client.clone();
    let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
    let (dropped_tx, dropped_rx) = std::sync::mpsc::sync_channel(1);
    let dispatcher = core
        .runtime
        .spawn(async move {
            let _drop = TaskDrop(Some(dropped_tx));
            started_tx.send(()).unwrap();
            std::future::pending::<()>().await;
        })
        .unwrap();
    core.dispatchers.lock().unwrap().push(dispatcher);
    started_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("test dispatcher did not start");

    let caller = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    caller.block_on(async { core.shutdown() });

    let error = core
        .list_sessions(HostConfig::default(), String::new())
        .unwrap_err();
    assert!(matches!(error, TntmuxError::Closed { .. }));
    assert!(matches!(
        caller.block_on(client.list_sessions(&Host::default(), None)),
        Err(CoreError::Closed)
    ));
    drop(caller);
    dropped_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("runtime cancellation did not release dispatcher resources");
    core.shutdown();
}

#[test]
fn terminal_shutdown_cancels_runtime_after_core_reports_unconfirmed_drain() {
    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    let client = core.client.clone();
    let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
    let (dropped_tx, dropped_rx) = std::sync::mpsc::sync_channel(1);
    let dispatcher = core
        .runtime
        .spawn(async move {
            let _drop = TaskDrop(Some(dropped_tx));
            started_tx.send(()).unwrap();
            std::future::pending::<()>().await;
        })
        .unwrap();
    core.dispatchers.lock().unwrap().push(dispatcher);
    started_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("test dispatcher did not start");

    let started = std::time::Instant::now();
    core.finish_shutdown(
        tokio::time::Instant::now() + Duration::from_millis(100),
        Ok(Err(CoreError::Timeout(Deadline::Lifecycle))),
    );
    assert!(started.elapsed() < Duration::from_secs(1));
    assert!(matches!(
        core.list_sessions(HostConfig::default(), String::new())
            .unwrap_err(),
        TntmuxError::Closed { .. }
    ));
    let verifier = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    assert!(matches!(
        verifier.block_on(client.list_sessions(&Host::default(), None)),
        Err(CoreError::Closed)
    ));
    dropped_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("failed graceful drain left dispatcher resources alive");
    core.shutdown();
}

#[test]
fn expired_graceful_deadline_still_gets_an_independent_runtime_shutdown_window() {
    let core = TntmuxCore::new(CoreConfig::default()).unwrap();
    let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
    let (release_tx, release_rx) = std::sync::mpsc::sync_channel(1);
    let (finished_tx, finished_rx) = std::sync::mpsc::sync_channel(1);
    core.runtime
        .spawn(async move {
            tokio::task::spawn_blocking(move || {
                started_tx.send(()).unwrap();
                release_rx.recv().unwrap();
                finished_tx.send(()).unwrap();
            })
            .await
            .unwrap();
        })
        .unwrap();
    started_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("blocking runtime work did not start");

    let started = std::time::Instant::now();
    core.finish_shutdown(
        tokio::time::Instant::now(),
        Ok(Err(CoreError::Timeout(Deadline::Lifecycle))),
    );
    let elapsed = started.elapsed();
    assert!(
        elapsed >= Duration::from_millis(900),
        "runtime shutdown reused the expired actor deadline: {elapsed:?}"
    );
    assert!(
        elapsed < Duration::from_secs(2),
        "runtime shutdown exceeded its independent cap: {elapsed:?}"
    );

    release_tx.send(()).unwrap();
    finished_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("leaked blocking runtime work did not finish after release");
    core.shutdown();
}
