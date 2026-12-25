use std::collections::BTreeMap;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Duration;

use tokio::sync::mpsc;

use crate::control::frame::{PaneId, WindowId};
use crate::control::model::{ModelChange, PaneMetadata, SessionModel};

use super::TestPause;
use super::delivery::{Delivery, DeliveryState, EventReceiver, Subscriber, publish_changes};
use super::events::{CloseReason, SequencedEvent, SessionEvent, StructureChange, model_event};
use super::lock;
use super::output::OutputDemands;

#[test]
fn model_changes_translate_without_protocol_knowledge_in_ffi() {
    assert_eq!(
        model_event(ModelChange::PanePaused { pane: PaneId(7) }),
        Some(SessionEvent::Structure(StructureChange::PanePaused {
            pane: PaneId(7)
        }))
    );
    assert_eq!(
        model_event(ModelChange::PaneMetadata(Some(PaneMetadata::Title {
            pane: PaneId(2),
            title: b"vim".to_vec()
        }))),
        Some(SessionEvent::PaneMetadata(PaneMetadata::Title {
            pane: PaneId(2),
            title: b"vim".to_vec()
        }))
    );
    assert_eq!(
        model_event(ModelChange::ResyncRequired { pane: PaneId(0) }),
        None
    );
}

#[tokio::test]
async fn bounded_receiver_reports_lag_and_close() {
    let state = DeliveryState::new();
    let (tx, rx) = mpsc::channel(1);
    let subscriber = Subscriber {
        tx,
        state: Arc::clone(&state),
    };
    let mut receiver = EventReceiver { rx, state };
    let event = |sequence| {
        Arc::new(SequencedEvent {
            sequence,
            event: SessionEvent::PaneDelta {
                pane: PaneId(0),
                bytes: vec![b'x'],
            },
        })
    };
    subscriber.send(&event(1));
    subscriber.send(&event(2));
    assert!(matches!(
        receiver.recv().await,
        Delivery::ResyncRequired { latest_sequence: 2 }
    ));
    assert!(matches!(receiver.recv().await, Delivery::Event(e, _) if e.sequence == 1));
    subscriber.send(&event(3));
    receiver.state.close(CloseReason::Detached);
    subscriber.send(&event(4));
    assert!(matches!(receiver.recv().await, Delivery::Event(e, _) if e.sequence == 3));
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(1), receiver.recv())
            .await
            .expect("closed state did not wake a receiver while its sender remained live"),
        Delivery::Closed(CloseReason::Detached)
    ));
    assert_eq!(receiver.state.queued_bytes.load(Ordering::SeqCst), 0);
    drop(subscriber);
}

#[tokio::test]
async fn receiver_rechecks_an_event_accepted_after_observing_empty_before_close() {
    let state = DeliveryState::new();
    let pause = TestPause::new();
    *lock(&state.after_empty) = Some(Arc::clone(&pause));
    let (tx, rx) = mpsc::channel(1);
    let subscriber = Subscriber {
        tx,
        state: Arc::clone(&state),
    };
    let receiver_state = Arc::clone(&state);
    let receiving = tntmux_testkit::spawn(async move {
        let mut receiver = EventReceiver {
            rx,
            state: receiver_state,
        };
        let delivery = receiver.recv().await;
        (delivery, receiver)
    });
    pause.reached.notified().await;

    subscriber.send(&Arc::new(SequencedEvent {
        sequence: 17,
        event: SessionEvent::PaneDelta {
            pane: PaneId(1),
            bytes: vec![b'x'],
        },
    }));
    state.close(CloseReason::Detached);
    pause.resume.notify_one();

    let (delivery, mut receiver) = receiving.await;
    assert!(matches!(delivery, Delivery::Event(event, _) if event.sequence == 17));
    assert!(matches!(
        receiver.recv().await,
        Delivery::Closed(CloseReason::Detached)
    ));
    assert_eq!(state.queued_bytes.load(Ordering::SeqCst), 0);
}

#[tokio::test]
async fn receiver_rechecks_a_resync_accepted_after_observing_empty_before_close() {
    let state = DeliveryState::new();
    let pause = TestPause::new();
    *lock(&state.after_empty) = Some(Arc::clone(&pause));
    let (tx, rx) = mpsc::channel(1);
    let receiver_state = Arc::clone(&state);
    let receiving = tntmux_testkit::spawn(async move {
        let mut receiver = EventReceiver {
            rx,
            state: receiver_state,
        };
        let delivery = receiver.recv().await;
        (delivery, receiver)
    });
    pause.reached.notified().await;

    state.mark_lagged(23);
    state.close(CloseReason::TransportLost);
    pause.resume.notify_one();

    let (delivery, mut receiver) = receiving.await;
    assert!(matches!(
        delivery,
        Delivery::ResyncRequired {
            latest_sequence: 23
        }
    ));
    assert!(matches!(
        receiver.recv().await,
        Delivery::Closed(CloseReason::TransportLost)
    ));
    assert_eq!(state.queued_bytes.load(Ordering::SeqCst), 0);
    drop(tx);
}

#[tokio::test]
async fn canonical_baseline_replacement_requests_listener_resync() {
    let state = DeliveryState::new();
    let (tx, rx) = mpsc::channel(1);
    let mut subscribers = BTreeMap::new();
    subscribers.insert(
        1,
        Subscriber {
            tx,
            state: Arc::clone(&state),
        },
    );
    let mut receiver = EventReceiver { rx, state };
    let waiting = tntmux_testkit::spawn(async move { receiver.recv().await });
    tokio::task::yield_now().await;
    let mut sequence = 0;
    publish_changes(
        vec![ModelChange::ResyncRequired { pane: PaneId(0) }],
        &subscribers,
        &mut sequence,
        &OutputDemands::new(),
        &SessionModel::default(),
    );
    assert_eq!(sequence, 1);
    assert!(matches!(
        tokio::time::timeout(Duration::from_secs(1), waiting)
            .await
            .expect("resync wakes an already-waiting receiver"),
        Delivery::ResyncRequired { latest_sequence: 1 }
    ));
}

#[tokio::test]
async fn lagged_listener_does_not_block_peer_delivery() {
    let slow_state = DeliveryState::new();
    let (slow_tx, slow_rx) = mpsc::channel(1);
    let fast_state = DeliveryState::new();
    let (fast_tx, fast_rx) = mpsc::channel(2);
    let mut subscribers = BTreeMap::new();
    subscribers.insert(
        1,
        Subscriber {
            tx: slow_tx,
            state: Arc::clone(&slow_state),
        },
    );
    subscribers.insert(
        2,
        Subscriber {
            tx: fast_tx,
            state: Arc::clone(&fast_state),
        },
    );
    let mut slow = EventReceiver {
        rx: slow_rx,
        state: slow_state,
    };
    let mut fast = EventReceiver {
        rx: fast_rx,
        state: fast_state,
    };
    let mut sequence = 0;
    publish_changes(
        vec![
            ModelChange::PaneDelta {
                pane: PaneId(1),
                bytes: b"one".to_vec(),
            },
            ModelChange::PaneDelta {
                pane: PaneId(1),
                bytes: b"two".to_vec(),
            },
        ],
        &subscribers,
        &mut sequence,
        &OutputDemands::new(),
        &SessionModel::default(),
    );

    assert!(matches!(fast.recv().await, Delivery::Event(e, _) if e.sequence == 1));
    assert!(matches!(fast.recv().await, Delivery::Event(e, _) if e.sequence == 2));
    assert!(matches!(
        slow.recv().await,
        Delivery::ResyncRequired { latest_sequence: 2 }
    ));
    assert!(matches!(slow.recv().await, Delivery::Event(e, _) if e.sequence == 1));
    // The dropped event never counts as delivered: the next one names the last
    // queued event, which the resync's snapshot already covers.
    publish_changes(
        vec![ModelChange::PaneDelta {
            pane: PaneId(1),
            bytes: b"three".to_vec(),
        }],
        &subscribers,
        &mut sequence,
        &OutputDemands::new(),
        &SessionModel::default(),
    );
    assert!(matches!(slow.recv().await, Delivery::Event(e, 1) if e.sequence == 3));
}

#[tokio::test]
async fn fanout_queues_share_the_sequenced_event() {
    let first_state = DeliveryState::new();
    let (first_tx, first_rx) = mpsc::channel(1);
    let second_state = DeliveryState::new();
    let (second_tx, second_rx) = mpsc::channel(1);
    let mut subscribers = BTreeMap::new();
    subscribers.insert(
        1,
        Subscriber {
            tx: first_tx,
            state: Arc::clone(&first_state),
        },
    );
    subscribers.insert(
        2,
        Subscriber {
            tx: second_tx,
            state: Arc::clone(&second_state),
        },
    );
    let mut first = EventReceiver {
        rx: first_rx,
        state: first_state,
    };
    let mut second = EventReceiver {
        rx: second_rx,
        state: second_state,
    };
    let mut sequence = 0;
    publish_changes(
        vec![ModelChange::PaneDelta {
            pane: PaneId(1),
            bytes: b"shared".to_vec(),
        }],
        &subscribers,
        &mut sequence,
        &OutputDemands::new(),
        &SessionModel::default(),
    );

    let Delivery::Event(first, _) = first.recv().await else {
        panic!("first listener did not receive the event");
    };
    let Delivery::Event(second, _) = second.recv().await else {
        panic!("second listener did not receive the event");
    };
    assert!(Arc::ptr_eq(&first, &second));
}

#[tokio::test]
async fn window_leases_get_only_their_windows_pane_output_and_each_names_its_previous() {
    use crate::control::model::PaneState;
    let mut model = SessionModel::default();
    for (pane, window) in [(1, 2), (2, 3)] {
        model.panes.insert(
            PaneId(pane),
            PaneState {
                window: WindowId(window),
                title: Vec::new(),
                command: None,
                pid: None,
                content: Default::default(),
                mouse_mode: None,
                cursor: None,
                bracketed_paste: None,
                paused: false,
                last_input: None,
            },
        );
    }
    // 1 is unrestricted, 2 shows window 2, and 3 is hidden.
    let demands: OutputDemands =
        BTreeMap::from([(1, None), (2, Some(Some(WindowId(2)))), (3, Some(None))]);
    let mut subscribers = BTreeMap::new();
    let mut receivers = BTreeMap::new();
    for id in 1..=3 {
        let state = DeliveryState::new();
        let (tx, rx) = mpsc::channel(8);
        subscribers.insert(
            id,
            Subscriber {
                tx,
                state: Arc::clone(&state),
            },
        );
        receivers.insert(id, EventReceiver { rx, state });
    }
    let delta = |pane, bytes: &[u8]| ModelChange::PaneDelta {
        pane: PaneId(pane),
        bytes: bytes.to_vec(),
    };
    let mut sequence = 0;
    publish_changes(
        vec![
            delta(1, b"own"),
            delta(2, b"sibling"),
            ModelChange::LayoutChanged {
                window: WindowId(3),
            },
            delta(1, b"own again"),
            // A pane the model does not place reaches only unrestricted listeners.
            delta(9, b"unplaced"),
        ],
        &subscribers,
        &mut sequence,
        &demands,
        &model,
    );
    drop(subscribers);
    let mut received = BTreeMap::new();
    for (id, receiver) in &mut receivers {
        let mut events = Vec::new();
        while let Delivery::Event(event, previous) = receiver.recv().await {
            events.push((event.sequence, previous));
        }
        received.insert(*id, events);
    }
    assert_eq!(received[&1], [(1, 0), (2, 1), (3, 2), (4, 3), (5, 4)]);
    assert_eq!(received[&2], [(1, 0), (3, 1), (4, 3)]);
    assert_eq!(received[&3], [(3, 0)]);
}

#[test]
fn a_pane_resync_reaches_only_the_subscribers_that_show_that_pane() {
    use crate::control::model::PaneState;
    let mut model = SessionModel::default();
    for (pane, window) in [(1, 2), (2, 3)] {
        model.panes.insert(
            PaneId(pane),
            PaneState {
                window: WindowId(window),
                title: Vec::new(),
                command: None,
                pid: None,
                content: Default::default(),
                mouse_mode: None,
                cursor: None,
                bracketed_paste: None,
                paused: false,
                last_input: None,
            },
        );
    }
    // 1 is unrestricted, 2 shows window 2, 3 is hidden and 4 never chose.
    let demands: OutputDemands =
        BTreeMap::from([(1, None), (2, Some(Some(WindowId(2)))), (3, Some(None))]);
    let lagged = |pane| {
        let subscribers: BTreeMap<_, _> = (1..=4)
            .map(|id| {
                let (tx, _rx) = mpsc::channel(1);
                (
                    id,
                    Subscriber {
                        tx,
                        state: DeliveryState::new(),
                    },
                )
            })
            .collect();
        let mut sequence = 6;
        publish_changes(
            vec![ModelChange::ResyncRequired { pane: PaneId(pane) }],
            &subscribers,
            &mut sequence,
            &demands,
            &model,
        );
        assert_eq!(sequence, 7, "every change takes a sequence");
        subscribers
            .iter()
            .filter(|(_, subscriber)| subscriber.state.lagged_at.load(Ordering::SeqCst) == 7)
            .map(|(id, _)| *id)
            .collect::<Vec<_>>()
    };
    assert_eq!(lagged(1), [1, 2, 4]);
    assert_eq!(lagged(2), [1, 4], "window 3 is nobody's chosen window");
    assert_eq!(
        lagged(9),
        [1, 4],
        "an unplaced pane reaches only unrestricted listeners"
    );
}
