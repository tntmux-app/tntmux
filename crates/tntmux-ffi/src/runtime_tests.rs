use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::runtime::RuntimeOwner;
use crate::{RetryClass, TntmuxError};

#[test]
fn a_panicking_call_is_internal_unless_the_core_shut_down_meanwhile() {
    let runtime = RuntimeOwner::new().unwrap();
    let panicked: Result<(), _> = runtime.block_on(async { panic!("deliberate panic in a call") });
    assert!(matches!(
        panicked,
        Err(TntmuxError::Internal {
            retry: RetryClass::Transient
        })
    ));
    // Shut down during the call: the runtime is taken before the call panics.
    let taken = Arc::new(Mutex::new(None));
    let (owner, slot) = (Arc::clone(&runtime), Arc::clone(&taken));
    let closed: Result<(), _> = runtime.block_on(async move {
        *slot.lock().unwrap() = owner.take();
        panic!("deliberate panic after shutdown");
    });
    assert!(matches!(
        closed,
        Err(TntmuxError::Closed {
            retry: RetryClass::Fatal
        })
    ));
    let taken = taken.lock().unwrap().take();
    taken.expect("the taken runtime").shutdown_background();
}

#[test]
fn runtime_take_does_not_wait_for_in_flight_block_on() {
    let runtime = RuntimeOwner::new().unwrap();
    let worker_runtime = Arc::clone(&runtime);
    let (started_tx, started_rx) = std::sync::mpsc::sync_channel(1);
    let (release_tx, release_rx) = std::sync::mpsc::sync_channel(1);
    let worker = std::thread::spawn(move || {
        worker_runtime.block_on(async move {
            started_tx.send(()).unwrap();
            release_rx.recv().unwrap();
        })
    });
    started_rx
        .recv_timeout(Duration::from_secs(1))
        .expect("blocking call started");

    let taker_runtime = Arc::clone(&runtime);
    let (taken_tx, taken_rx) = std::sync::mpsc::sync_channel(1);
    let taker = std::thread::spawn(move || {
        let runtime = taker_runtime.take();
        taken_tx.send(()).unwrap();
        runtime
    });
    let taken_promptly = taken_rx.recv_timeout(Duration::from_secs(1)).is_ok();
    release_tx.send(()).unwrap();
    assert!(worker.join().unwrap().is_ok());
    let owned_runtime = taker.join().unwrap();
    assert!(taken_promptly, "runtime take waited behind block_on");
    owned_runtime.unwrap().shutdown_background();
}
