use crate::fixtures_tests::{received, registered};
use crate::raw_output::{RawOutput, RawOutputError, test_callback::address};

#[test]
fn registration_refuses_zero_and_a_second_address() {
    let output = RawOutput::default();
    assert_eq!(output.register(0), Err(RawOutputError::ZeroAddress));
    assert_eq!(output.register(address()), Ok(()));
    assert_eq!(
        output.register(address()),
        Err(RawOutputError::AlreadyRegistered)
    );
}

#[test]
fn leases_need_registration_and_bind_in_any_order() {
    let unregistered = RawOutput::default();
    assert_eq!(unregistered.bind(0), Ok(0), "0 keeps uniffi delivery");
    assert_eq!(unregistered.bind(5), Err(RawOutputError::NotRegistered));
    assert!(!unregistered.deliver(5, 1, 1, 0, b"x"));
    let output = registered();
    assert_eq!(output.bind(9), Ok(9));
    assert_eq!(
        output.bind(5),
        Ok(5),
        "sessions opening at once bind in either order"
    );
    assert_eq!(output.bind(0), Ok(0));
}

#[test]
fn deltas_arrive_with_their_bytes_in_order_including_empty_and_large_ones() {
    let output = registered();
    let lease = 101;
    let large: Vec<u8> = (0..(1 << 20)).map(|i| (i % 251) as u8).collect();
    assert!(output.deliver(lease, 7, 10, 9, b"first"));
    assert!(output.deliver(lease, 7, 11, 10, b""));
    assert!(output.deliver(lease, 8, 12, 11, &large));
    assert_eq!(
        received(lease),
        vec![
            (lease, 7, 10, 9, b"first".to_vec()),
            (lease, 7, 11, 10, Vec::new()),
            (lease, 8, 12, 11, large),
        ]
    );
}
