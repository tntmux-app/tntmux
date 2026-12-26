//! Replay checked-in fixtures through the framing and layout parsers.
//!
//! The `.raw` streams are byte captures of real `tmux -C` sessions
//! (the harness's tmux 3.6 and 3.2a, the floor; regenerate them with
//! `scripts/capture-control-stream.sh -t <version>`); `layouts.tsv` pairs real
//! `#{window_layout}` strings with `list-panes` geometry truth
//! (`scripts/gen-layout-fixtures.sh`). No tmux needed at test time.

use tntmux_core::control::frame::{Event, FrameParser, PaneId};
use tntmux_core::control::layout::parse_layout;

fn fixture(name: &str) -> Vec<u8> {
    let path = format!("{}/tests/fixtures/{name}", env!("CARGO_MANIFEST_DIR"));
    std::fs::read(&path).unwrap_or_else(|e| panic!("read {path}: {e}"))
}

/// Notifications real tmux emits that are outside `control::frame`'s
/// typed events: they must surface as `Unknown` (forward-compat), never
/// `Malformed`.
const UNKNOWN_ALLOWLIST: &[&str] = &[
    "%sessions-changed",
    "%unlinked-window-close",
    "%unlinked-window-add",
    "%window-pane-changed",
    "%client-session-changed",
    "%client-detached",
    "%paste-buffer-changed",
    "%paste-buffer-deleted",
];

fn subslice(haystack: &[u8], needle: &[u8]) -> bool {
    haystack.windows(needle.len()).any(|w| w == needle)
}

fn replay(name: &str) {
    let raw = fixture(name);

    // Deliberately awkward chunk size: exercises the partial-line
    // buffering on a real stream (unit tests fuzz every split point).
    let mut parser = FrameParser::new();
    let mut events = Vec::new();
    for chunk in raw.chunks(7) {
        events.extend(parser.feed(chunk));
    }
    events.extend(parser.finish());

    let mut saw_error_reply = false;
    let mut saw_body_reply = false;
    let mut saw_escaped_output = false;
    let mut saw_layout = false;
    let mut saw_session_changed = false;
    let mut saw_session_renamed = false;
    let mut saw_window_add = false;
    let mut saw_window_renamed = false;

    for event in &events {
        match event {
            Event::Malformed { line, why } => panic!(
                "{name}: Malformed ({why}): {:?}",
                String::from_utf8_lossy(line)
            ),
            Event::Unknown { line } => {
                let text = String::from_utf8_lossy(line);
                let word = text.split(' ').next().unwrap_or("");
                assert!(
                    UNKNOWN_ALLOWLIST.contains(&word),
                    "{name}: unexpected Unknown: {text:?}"
                );
            }
            Event::Reply(r) if r.error => saw_error_reply = true,
            Event::Reply(r) if !r.body.is_empty() => saw_body_reply = true,
            Event::Output { data, .. } => {
                // The driver's `printf` output (raw ESC, CR, backslash, and TAB)
                // proves the octal unescaping round-tripped.
                if subslice(data, b"X c:\r b:\\ t:\t>") && subslice(data, b"\x1b[1m") {
                    saw_escaped_output = true;
                }
            }
            Event::LayoutChange {
                layout,
                visible_layout,
                ..
            } => {
                saw_layout = true;
                // Cross-module: a live layout string must parse and
                // describe the split the driver created.
                let parsed = parse_layout(layout).expect("live layout parses");
                assert!(parsed.panes().len() >= 2, "{name}: split had <2 panes");
                if let Some(v) = visible_layout {
                    parse_layout(v).expect("visible layout parses");
                }
            }
            Event::SessionChanged { .. } => saw_session_changed = true,
            Event::SessionRenamed { name: n, .. } => {
                assert_eq!(n, b"cap renamed", "{name}: rename payload");
                saw_session_renamed = true;
            }
            Event::WindowAdd { .. } => saw_window_add = true,
            Event::WindowRenamed { .. } => saw_window_renamed = true,
            _ => {}
        }
    }

    assert!(saw_error_reply, "{name}: no %error reply");
    assert!(saw_body_reply, "{name}: no reply with a body");
    assert!(
        saw_escaped_output,
        "{name}: escape round-trip output missing"
    );
    assert!(saw_layout, "{name}: no %layout-change");
    assert!(saw_session_changed, "{name}: no %session-changed");
    assert!(saw_session_renamed, "{name}: no %session-renamed");
    assert!(saw_window_add, "{name}: no %window-add");
    assert!(saw_window_renamed, "{name}: no %window-renamed");
    assert_eq!(
        events.last(),
        Some(&Event::Exit { reason: None }),
        "{name}: stream must end with %exit"
    );
}

#[test]
fn tmux_3_6_capture_replays_clean() {
    replay("control-stream-3.6.raw");
}

#[test]
fn tmux_3_2a_capture_replays_clean() {
    replay("control-stream-3.2a.raw");
}

/// Round-trip matches `list-panes` on every fixture.
#[test]
fn layout_fixtures_match_list_panes_truth() {
    let tsv = String::from_utf8(fixture("layouts.tsv")).expect("utf8 tsv");
    let mut checked = 0;
    for line in tsv.lines() {
        let mut cols = line.split('\t');
        let (Some(name), Some(layout), Some(truth)) = (cols.next(), cols.next(), cols.next())
        else {
            panic!("bad fixture line: {line:?}");
        };

        let parsed = parse_layout(layout).unwrap_or_else(|e| panic!("{name}: {e}"));
        let mut got = parsed.panes();
        got.sort_by_key(|(id, _)| *id);

        let mut want: Vec<(PaneId, (u16, u16, u16, u16))> = truth
            .split(';')
            .map(|entry| {
                let f: Vec<&str> = entry.split(',').collect();
                assert_eq!(f.len(), 5, "{name}: bad truth entry {entry:?}");
                let id = f[0].strip_prefix('%').expect("pane id sigil");
                (
                    PaneId(id.parse().unwrap()),
                    (
                        f[1].parse().unwrap(),
                        f[2].parse().unwrap(),
                        f[3].parse().unwrap(),
                        f[4].parse().unwrap(),
                    ),
                )
            })
            .collect();
        want.sort_by_key(|(id, _)| *id);

        let got_flat: Vec<(PaneId, (u16, u16, u16, u16))> = got
            .into_iter()
            .map(|(id, g)| (id, (g.x, g.y, g.w, g.h)))
            .collect();
        assert_eq!(got_flat, want, "{name}: geometry mismatch");
        checked += 1;
    }
    assert!(checked >= 9, "expected ≥9 fixtures, found {checked}");
}
