use super::fixtures_tests::checksummed;
use super::rows::{parse_session_line, parse_window_line};
use crate::control::frame::{SessionId, WindowId};

#[test]
fn window_lines_need_a_whole_index_before_active() {
    let layout = checksummed("80x24,0,0,1");
    let line = format!("@1\t3\t1\t{layout}\t{layout}\tname\twith tab");
    let parsed = parse_window_line(line.as_bytes()).unwrap();
    assert_eq!(
        (parsed.window, parsed.index, parsed.active),
        (WindowId(1), 3, true)
    );
    assert_eq!(parsed.name, b"name\twith tab");
    assert_eq!(parsed.visible_layout, layout);
    for index in ["", "-1", "+5", "4294967296", "x"] {
        let bad = format!("@1\t{index}\t1\t{layout}\t{layout}\tname");
        assert!(parse_window_line(bad.as_bytes()).is_none(), "{index:?}");
    }
    // The format before indexes, or one without a visible layout, is refused, never read shifted.
    let old = format!("@1\t1\t{layout}\t{layout}\tname");
    assert!(parse_window_line(old.as_bytes()).is_none());
    let unzoomable = format!("@1\t3\t0\t{layout}\tname");
    assert!(parse_window_line(unzoomable.as_bytes()).is_none());
}

#[test]
fn seed_identity_is_typed_and_keeps_tabs_in_renamed_sessions() {
    let (id, name, identity) = parse_session_line(b"$0\t123\t100\t101\trenamed\twork").unwrap();
    assert_eq!(id, SessionId(0));
    assert_eq!(name, b"renamed\twork");
    assert_eq!(
        identity,
        crate::ops::SessionIdentity {
            server_pid: 123,
            server_started: 100,
            session_created: 101
        }
    );
    for line in [
        b"$0\t0\t100\t101\tx".as_slice(),
        b"$0\t123\t\t101\tx",
        b"$0\t123\t100\tx\tx",
        b"$0\t123\t100\t101",
        b"$0\tname",
    ] {
        assert!(parse_session_line(line).is_none());
    }
}
