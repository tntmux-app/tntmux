use super::fixtures_tests::seeded_client;
use crate::control::frame::PaneId;
use std::time::Duration;

#[test]
fn a_cr_after_text_waits_its_enter_gap_on_the_server() {
    let (mut client, _) = seeded_client();
    let pane = PaneId(1);
    let gap = Duration::from_millis(50);
    let keys = |pane: PaneId, bytes: &[u8]| {
        let hex: Vec<_> = bytes.iter().map(|b| format!("{b:02x}")).collect();
        format!("send-keys -t %{} -H {}\n", pane.0, hex.join(" "))
    };
    let wait = |seconds: &str| format!("run-shell -d {seconds}\n");
    // Without a gap, as ever: one send-keys.
    assert_eq!(
        client.send_bytes(pane, b"hi\r", Duration::ZERO),
        [keys(pane, b"hi\r")]
    );
    // A CR after text: the text, tmux's wait, then the CR with what follows it.
    assert_eq!(
        client.send_bytes(pane, b"hi\rx", gap),
        [keys(pane, b"hi"), wait("0.050"), keys(pane, b"\rx")]
    );
    // A CR in a later call follows the last byte sent before it, the `x`.
    assert_eq!(
        client.send_bytes(pane, b"\r", gap),
        [wait("0.050"), keys(pane, b"\r")]
    );
    // A CR after a CR or an escape waits for nothing; nor does pane 0, sent nothing yet.
    assert_eq!(
        client.send_bytes(pane, b"\r\x1b\r", gap),
        [keys(pane, b"\r\x1b\r")]
    );
    assert_eq!(
        client.send_bytes(PaneId(0), b"\r", gap),
        [keys(PaneId(0), b"\r")]
    );
    // A bracketed paste ends with text: its closing marker's `~`. UTF-8 is text too.
    client.send_paste(pane, b"pasted", true);
    assert_eq!(
        client.send_bytes(pane, b"\r", Duration::from_millis(1250)),
        [wait("1.250"), keys(pane, b"\r")]
    );
    assert_eq!(
        client.send_bytes(pane, "é\r".as_bytes(), gap),
        [keys(pane, "é".as_bytes()), wait("0.050"), keys(pane, b"\r")]
    );
    // A pane the model doesn't know keeps no last byte.
    assert_eq!(
        client.send_bytes(PaneId(99), b"a", gap),
        [keys(PaneId(99), b"a")]
    );
    assert_eq!(
        client.send_bytes(PaneId(99), b"\r", gap),
        [keys(PaneId(99), b"\r")]
    );
}
