use super::subscriptions::PANE_SUBSCRIPTIONS;
use super::{PaneContent, SessionClient};
use crate::control::frame::{Event, PaneId, Reply, WindowId};
use crate::control::layout::{layout_checksum, parse_layout};

/// An input modes reply: no mouse tracking, the cursor shown at the origin, plain keys.
pub(super) const MODES: &[u8] = b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t";

pub(super) fn text_lines(content: &PaneContent) -> Vec<Vec<u8>> {
    tntmux_testkit::terminal::text_lines(&content.seed, &content.deltas)
}

/// A seeded client of session `$0` whose window `@2`, named `"work\tname"`, holds
/// panes `%7` ("left") and `%8` ("right").
pub(super) fn two_pane_client() -> SessionClient {
    let mut client = SessionClient::new(200);
    let commands = client.start_seed();
    assert_eq!(commands.len(), 5);
    let layout = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork\tname");
    client.handle_event(reply(&[b"$0\t123\t100\t101\twork"]));
    client.handle_event(reply(&[window.as_bytes()]));
    client.handle_event(reply(&[b"%7\t@2\t\t", b"%8\t@2\t\t"]));
    subscribed(&mut client);
    captured(&mut client, &[b"left"]);
    captured(&mut client, &[b"right"]);
    assert!(client.seed_complete());
    assert_eq!(client.model().windows[&WindowId(2)].name, b"work\tname");
    client
}

pub(super) fn reply(body: &[&[u8]]) -> Event {
    Event::Reply(Reply {
        time: 1,
        num: 0,
        flags: 1,
        body: body.iter().map(|l| l.to_vec()).collect(),
        error: false,
    })
}

pub(super) fn error_reply() -> Event {
    Event::Reply(Reply {
        time: 1,
        num: 0,
        flags: 1,
        body: Vec::new(),
        error: true,
    })
}

pub(super) fn checksummed(body: &str) -> String {
    format!("{:04x},{body}", layout_checksum(body))
}

/// The command line that captures `pane`'s `depth` lines: its input modes, then its content.
pub(super) fn capture_line(pane: u64, depth: u32) -> String {
    format!(
        "display-message -p -t %{pane} '#{{mouse_standard_flag}}\t#{{mouse_button_flag}}\t#{{mouse_all_flag}}\t#{{mouse_sgr_flag}}\t#{{mouse_utf8_flag}}\t#{{cursor_x}}\t#{{cursor_y}}\t#{{cursor_flag}}\t#{{keypad_cursor_flag}}\t#{{keypad_flag}}\t#{{bracket_paste_flag}}\t#{{cursor_shape}}\t#{{cursor_blinking}}' ; capture-pane -p -e -J -S -{depth} -t %{pane}\n"
    )
}

/// Answers a capture ([`capture_line`]): its input modes, then `body`, the pane's content.
pub(super) fn captured(client: &mut SessionClient, body: &[&[u8]]) -> Vec<String> {
    let mut out = client.handle_event(reply(&[MODES]));
    out.extend(client.handle_event(reply(body)));
    out
}

/// Answers each of `commands` as tmux would: a capture with [`MODES`] and `content`, anything
/// else with an empty reply. Returns what the answers asked to send next.
pub(super) fn answer(
    client: &mut SessionClient,
    commands: &[String],
    content: &[u8],
) -> Vec<String> {
    let mut out = Vec::new();
    for command in commands {
        if command.contains("; capture-pane") {
            out.extend(captured(client, &[content]));
        } else {
            out.extend(client.handle_event(reply(&[])));
        }
    }
    out
}

/// Answers a seed's pane title and program subscriptions.
pub(super) fn subscribed(client: &mut SessionClient) {
    for _ in PANE_SUBSCRIPTIONS {
        assert!(client.handle_event(reply(&[])).is_empty());
    }
}

/// Drive a canned single-window, two-pane seed to completion.
/// Returns the client and the commands it asked to send.
pub(super) fn seeded_client() -> (SessionClient, Vec<String>) {
    let mut c = SessionClient::new(200);
    let sent = seed_canned(&mut c);
    assert!(c.seed_complete(), "canned seed did not complete");
    (c, sent)
}

/// Start `c`'s seed and answer it with [`seeded_client`]'s canned session.
pub(super) fn seed_canned(c: &mut SessionClient) -> Vec<String> {
    let mut sent = c.start_seed();
    let layout = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,1}");
    let window_line = format!("@0\t0\t1\t{layout}\t{layout}\tmain");
    sent.extend(c.handle_event(reply(&[b"$0\t123\t100\t101\tcanned"]))); // display-message
    sent.extend(c.handle_event(reply(&[window_line.as_bytes()]))); // list-windows
    sent.extend(c.handle_event(reply(&[b"%0\t@0\t\t", b"%1\t@0\t\t"]))); // list-panes
    subscribed(c);
    sent.extend(captured(c, &[b"pane zero line"])); // capture %0
    sent.extend(captured(c, &[b"pane one line"])); // capture %1
    sent
}

pub(super) fn visibility_client() -> SessionClient {
    let (mut client, _) = seeded_client();
    let mut sibling = client.model.windows[&WindowId(0)].clone();
    sibling.layout = Some(parse_layout(&checksummed("80x24,0,0,2")).unwrap());
    sibling.visible_layout = sibling.layout.clone();
    client.model.windows.insert(WindowId(1), sibling);
    let mut pane = client.model.panes[&PaneId(0)].clone();
    pane.window = WindowId(1);
    client.model.panes.insert(PaneId(2), pane);
    client.seeded.insert(PaneId(2));
    client
}
