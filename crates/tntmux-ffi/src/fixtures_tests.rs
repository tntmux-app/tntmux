use std::sync::Mutex;

use crate::raw_output::{RawOutput, test_callback::address};

type Received = (u64, u64, u64, u64, Vec<u8>);

/// Every delivery the test callback saw; tests share it, so each filters by its own lease.
pub(super) static RECEIVED: Mutex<Vec<Received>> = Mutex::new(Vec::new());

pub(super) fn received(lease: u64) -> Vec<Received> {
    RECEIVED
        .lock()
        .unwrap()
        .iter()
        .filter(|delivery| delivery.0 == lease)
        .cloned()
        .collect()
}

pub(super) fn registered() -> RawOutput {
    let output = RawOutput::default();
    output.register(address()).unwrap();
    output
}
