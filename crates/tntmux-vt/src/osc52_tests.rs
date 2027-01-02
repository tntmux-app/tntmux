use crate::osc52::{MAX_CLIPBOARD_CHARS, Osc52Tracker};

#[test]
fn assembles_fragmented_writes_rejects_empty_and_suppresses_during_replay() {
    let mut tracker = Osc52Tracker::default();
    tracker.on_fragment(1, b"hel", true, false);
    tracker.on_fragment(1, b"lo!", false, true);
    assert_eq!(tracker.take_writes(), vec!["hello!"]);

    // Empty payloads (including malformed base64 reported as len 0 by libvterm) never wipe the
    // clipboard.
    tracker.on_fragment(1, b"", true, true);
    assert!(tracker.take_writes().is_empty());

    // Trailing fragment without an initial fragment is ignored.
    tracker.on_fragment(1, b"orphan", false, true);
    assert!(tracker.take_writes().is_empty());

    // Replay suppression blocks all clipboard writes and cancels in-flight fragments.
    tracker.on_fragment(1, b"partial", true, false);
    tracker.set_replaying(true);
    tracker.on_fragment(1, b"replayed", true, true);
    tracker.set_replaying(false);
    tracker.on_fragment(1, b"tail", false, true);
    assert!(tracker.take_writes().is_empty());
}

#[test]
fn enforces_char_cap_invalid_utf8_and_queue_bound() {
    let mut tracker = Osc52Tracker::default();

    // Invalid UTF-8 is dropped.
    tracker.on_fragment(1, &[0xff, 0xfe], true, true);
    assert!(tracker.take_writes().is_empty());

    // Exceeding 256 Ki-chars is dropped.
    let too_many_chars = vec![b'a'; MAX_CLIPBOARD_CHARS + 1];
    tracker.on_fragment(1, &too_many_chars, true, true);
    assert!(tracker.take_writes().is_empty());

    // Exceeding byte cap during streaming cancels cleanly.
    let huge = vec![b'x'; MAX_CLIPBOARD_CHARS * 4 + 1];
    tracker.on_fragment(1, &huge, true, false);
    tracker.on_fragment(1, b"end", false, true);
    assert!(tracker.take_writes().is_empty());

    // Bounded queue retains the newest 8 writes, and clear_all drains pending writes.
    for i in 0..10 {
        let s = format!("clip-{i}");
        tracker.on_fragment(1, s.as_bytes(), true, true);
    }
    let writes = tracker.take_writes();
    assert_eq!(writes.len(), 8);
    assert_eq!(writes[0], "clip-2");
    assert_eq!(writes[7], "clip-9");

    tracker.on_fragment(1, b"pending", true, true);
    tracker.clear_all();
    assert!(tracker.take_writes().is_empty());
}
