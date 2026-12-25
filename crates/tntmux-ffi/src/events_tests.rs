use std::sync::{Arc, Mutex};

use tntmux_core::client::StructureChange;

use crate::events::deliver_delta;
use crate::fixtures_tests::{received, registered};
use crate::raw_output::RawOutput;
use crate::{StructureEvent, StructureKind};

#[test]
fn structure_translation_is_typed() {
    let event: StructureEvent = StructureChange::WindowRenamed {
        window: tntmux_core::control::frame::WindowId(7),
        name: b"editor".to_vec(),
    }
    .into();
    assert_eq!(event.kind, StructureKind::WindowRenamed);
    assert_eq!(event.window_id, Some(7));
    assert_eq!(event.name.as_deref(), Some("editor"));
}

#[test]
fn dispatch_takes_the_raw_path_only_for_a_leased_session_with_a_callback() {
    #[derive(Default)]
    struct Listener(Mutex<Vec<(u64, u64, Vec<u8>)>>);
    impl crate::EventListener for Listener {
        fn on_pane_delta(&self, pane_id: u64, sequence: u64, bytes: Vec<u8>, _: u64) {
            self.0.lock().unwrap().push((pane_id, sequence, bytes));
        }
        fn on_structure(&self, _: u64, _: crate::StructureEvent, _: u64) {}
        fn on_pane_metadata(&self, _: u64, _: crate::PaneMetadata, _: u64) {}
        fn on_resync_required(&self, _: u64) {}
        fn on_closed(&self, _: crate::CloseReason) {}
    }
    let recorded = Arc::new(Listener::default());
    let listener: Arc<dyn crate::EventListener> = recorded.clone();
    let lease = 202;
    deliver_delta(
        &Some((Arc::new(registered()), lease)),
        &listener,
        3,
        20,
        b"raw",
        19,
    );
    deliver_delta(&None, &listener, 3, 21, b"listener", 20);
    let unregistered = Arc::new(RawOutput::default());
    deliver_delta(
        &Some((unregistered, 203)),
        &listener,
        3,
        22,
        b"fallback",
        21,
    );
    assert_eq!(received(lease), vec![(lease, 3, 20, 19, b"raw".to_vec())]);
    assert!(received(203).is_empty());
    assert_eq!(
        *recorded.0.lock().unwrap(),
        vec![(3, 21, b"listener".to_vec()), (3, 22, b"fallback".to_vec())]
    );
}
