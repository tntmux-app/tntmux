use std::sync::atomic::{AtomicBool, AtomicUsize};
use std::sync::{Arc, Mutex, Weak};

use tokio::sync::Mutex as AsyncMutex;

use crate::control::frame::SessionId;
use crate::ops;
use crate::transport::Host;

use super::actor::ActorCommand;
use super::fixtures_tests::CountingTransport;
use super::task::{SessionControl, SessionTaskState, command_channel};
use super::{CoreClient, SessionKey, lock, register_if_running, resolve_session};

fn session_info(id: u64, name: &[u8]) -> ops::SessionInfo {
    ops::SessionInfo {
        id: SessionId(id),
        name: name.to_vec(),
        windows: 1,
        attached: 0,
        created: 1,
        identity: ops::SessionIdentity {
            server_pid: 123,
            server_started: 1,
            session_created: 1,
        },
    }
}

#[test]
fn dollar_number_resolves_only_as_a_stable_session_id() {
    let sessions = vec![session_info(9, b"$3"), session_info(3, b"other")];
    let resolved = resolve_session(sessions, "$3").unwrap();
    assert_eq!(resolved.id, SessionId(3));
    assert_eq!(resolved.name, b"other");
}

#[tokio::test]
async fn closing_existing_actor_falls_through_to_a_fresh_attach() {
    let (tx, mut commands) = command_channel();
    let control = Arc::new(SessionControl {
        tx,
        closed: Arc::new(AtomicBool::new(false)),
        listeners: Mutex::new(Vec::new()),
        task: Mutex::new(SessionTaskState::new()),
    });
    let attempt = tntmux_testkit::spawn(register_if_running(Some(control)));
    let command = commands.recv().await.expect("registration command");
    let ActorCommand::Register { reply } = command else {
        panic!("unexpected actor command");
    };
    drop(reply);

    assert!(attempt.await.unwrap().is_none());
}

#[test]
fn session_registry_prunes_only_fully_idle_entries() {
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let host = Host {
        name: "host".into(),
        ..Host::default()
    };
    let stale = SessionKey {
        host: host.clone(),
        socket_name: None,
        session: SessionId(1),
    };
    let opening = SessionKey {
        host,
        socket_name: None,
        session: SessionId(2),
    };
    lock(&client.inner.sessions).insert(stale.clone(), Weak::new());
    lock(&client.inner.sessions).insert(opening.clone(), Weak::new());
    lock(&client.inner.session_locks).insert(stale.clone(), Arc::new(AsyncMutex::new(())));
    let opening_gate = Arc::new(AsyncMutex::new(()));
    let opening_guard = Arc::clone(&opening_gate);
    lock(&client.inner.session_locks).insert(opening.clone(), opening_gate);

    client.prune_session_registry();
    assert!(!lock(&client.inner.sessions).contains_key(&stale));
    assert!(!lock(&client.inner.session_locks).contains_key(&stale));
    assert!(lock(&client.inner.session_locks).contains_key(&opening));

    drop(opening_guard);
    client.prune_session_registry();
    assert!(!lock(&client.inner.session_locks).contains_key(&opening));
}
