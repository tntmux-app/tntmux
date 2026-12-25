use super::rows::{parse_capture_modes, parse_mouse_mode};
use super::subscriptions::PANE_SUBSCRIPTIONS;
use super::{CursorState, CursorStyle, MouseMode, MouseTracking, SessionClient, Tag};
use crate::control::frame::{Event, PaneId, Reply};

fn response(body: &[&[u8]], error: bool) -> Event {
    Event::Reply(Reply {
        time: 1,
        num: 1,
        flags: 1,
        body: body.iter().map(|line| line.to_vec()).collect(),
        error,
    })
}

fn begin(client: &mut SessionClient) -> Vec<String> {
    client.start_seed();
    client.handle_event(response(&[b"$0\t123\t100\t101\twork"], false));
    let layout = format!(
        "{:04x},80x24,0,0,0",
        super::super::layout::layout_checksum("80x24,0,0,0")
    );
    let line = format!("@0\t0\t1\t{layout}\t{layout}\twork");
    let mut commands = client.handle_event(response(&[line.as_bytes()], false));
    commands.extend(client.handle_event(response(&[b"%0\t@0\t\t"], false)));
    // The pane title and program subscriptions.
    for _ in PANE_SUBSCRIPTIONS {
        commands.extend(client.handle_event(response(&[], false)));
    }
    commands
}

#[test]
fn mouse_flags_are_typed_and_invalid_or_conflicting_flags_are_rejected() {
    for (flags, tracking) in [
        (b"0\t0\t0\t1\t1", MouseTracking::Off),
        (b"1\t0\t0\t1\t1", MouseTracking::Press),
        (b"0\t1\t0\t1\t1", MouseTracking::Drag),
        (b"0\t0\t1\t1\t1", MouseTracking::Motion),
    ] {
        assert_eq!(
            parse_mouse_mode(&fields(flags)),
            Some(MouseMode {
                tracking,
                sgr: true,
                utf8: true
            })
        );
    }
    for flags in [
        b"".as_slice(),
        b"0\t0\t0\t0",
        b"1\t1\t0\t0\t0",
        b"0\t0\t1\t2\t0",
        b"0\t0\t0\t0\t0\t0",
    ] {
        assert_eq!(parse_mouse_mode(&fields(flags)), None);
    }
}

fn fields(line: &[u8]) -> Vec<&[u8]> {
    line.split(|b| *b == b'\t').collect()
}

#[test]
fn capture_cursor_and_keypad_state_are_typed_and_malformed_replies_are_rejected() {
    use super::rows::CaptureModes;
    assert_eq!(
        parse_capture_modes(b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t1\tblock\t0"),
        Some(CaptureModes {
            mouse: MouseMode {
                tracking: MouseTracking::Drag,
                sgr: true,
                utf8: false
            },
            cursor: CursorState {
                x: 79,
                y: 23,
                visible: false,
                application_cursor: true,
                application_keypad: true,
                style: Some(CursorStyle::SteadyBlock),
            },
            bracketed_paste: Some(true),
        })
    );
    assert_eq!(
        parse_capture_modes(b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t")
            .map(|m| (m.cursor, m.bracketed_paste)),
        Some((
            CursorState {
                visible: true,
                ..CursorState::default()
            },
            None,
        ))
    );
    assert_eq!(
        parse_capture_modes(b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t0\tdefault\t0")
            .map(|m| (m.cursor.style, m.bracketed_paste)),
        Some((None, Some(false)))
    );
    for (suffix, expected) in [
        (b"default\t0".as_slice(), None),
        (b"default\t1", None),
        (b"\t", None),
        (b"block\t1", Some(CursorStyle::BlinkingBlock)),
        (b"block\t0", Some(CursorStyle::SteadyBlock)),
        (b"underline\t1", Some(CursorStyle::BlinkingUnderline)),
        (b"underline\t0", Some(CursorStyle::SteadyUnderline)),
        (b"bar\t1", Some(CursorStyle::BlinkingBar)),
        (b"bar\t0", Some(CursorStyle::SteadyBar)),
    ] {
        let mut line = b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t".to_vec();
        line.extend_from_slice(suffix);
        assert_eq!(
            parse_capture_modes(&line).map(|m| m.cursor.style),
            Some(expected),
            "{suffix:?}"
        );
    }
    for reply in [
        b"0\t1\t0\t1\t0".as_slice(),
        b"0\t1\t0\t1\t0\t79\t23\t0\t1",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t0",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t0\t0",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t0\tblock\t0\textra",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t2\t\t",
        b"0\t1\t0\t1\t0\t-1\t23\t0\t1\t1\t\t\t",
        b"0\t1\t0\t1\t0\t79\t70000\t0\t1\t1\t\t\t",
        b"0\t1\t0\t1\t0\t79\t23\t2\t1\t1\t\t\t",
        b"1\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\t\t",
        b"0\t1\t0\t1\t0\t\xff\t23\t0\t1\t1\t\t\t",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\tdefault\t",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\tdefault\t2",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\tblock\t",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\t\t0",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\tblock\t2",
        b"0\t1\t0\t1\t0\t79\t23\t0\t1\t1\t\tunknown\t0",
    ] {
        assert_eq!(parse_capture_modes(reply), None, "{reply:?}");
    }
}

#[test]
fn capture_restores_modes_only_after_both_replies_and_retains_only_post_capture_deltas() {
    let mut client = SessionClient::new(200);
    let commands = begin(&mut client);
    assert_eq!(commands.len(), 1);
    assert!(commands[0].starts_with("display-message -p -t %0 '#{mouse_standard_flag}"));
    assert!(commands[0].contains(
        "#{mouse_utf8_flag}\t#{cursor_x}\t#{cursor_y}\t#{cursor_flag}\t#{keypad_cursor_flag}\t#{keypad_flag}\t#{bracket_paste_flag}\t#{cursor_shape}\t#{cursor_blinking}'"
    ));
    assert!(commands[0].contains("' ; capture-pane -p -e -J -S -200 -t %0\n"));
    assert_eq!(commands[0].bytes().filter(|b| *b == b'\n').count(), 1);
    client.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"before".to_vec(),
    });
    client.handle_event(response(
        &[b"0\t1\t0\t1\t0\t7\t2\t0\t1\t0\t0\tbar\t0"],
        false,
    ));
    assert!(!client.seed_complete());
    client.handle_event(response(&[b"captured"], false));
    assert!(client.seed_complete());
    client.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"after".to_vec(),
    });
    let pane = &client.model().panes[&PaneId(0)];
    assert_eq!(
        pane.mouse_mode,
        Some(MouseMode {
            tracking: MouseTracking::Drag,
            sgr: true,
            utf8: false
        })
    );
    assert_eq!(
        pane.cursor,
        Some(CursorState {
            x: 7,
            y: 2,
            visible: false,
            application_cursor: true,
            application_keypad: false,
            style: Some(CursorStyle::SteadyBar),
        })
    );
    assert_eq!(pane.bracketed_paste, Some(false));
    assert_eq!(pane.content.seed, [b"captured".to_vec()]);
    assert_eq!(pane.content.deltas, b"after");
    client.reset();
    begin(&mut client);
    client.handle_event(response(
        &[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t1\t1\tdefault\t0"],
        false,
    ));
    client.handle_event(response(&[b"new baseline"], false));
    assert!(client.seed_complete());
    let pane = &client.model().panes[&PaneId(0)];
    assert_eq!(pane.mouse_mode, Some(MouseMode::default()));
    assert_eq!(
        pane.cursor,
        Some(CursorState {
            visible: true,
            application_keypad: true,
            ..CursorState::default()
        })
    );
    assert_eq!(pane.bracketed_paste, Some(true));
}

#[test]
fn failed_or_malformed_mode_query_cannot_publish_a_capture_and_retry_does_not_reuse_modes() {
    for (flags, error) in [
        (b"0\t1\t0\t1\t0\t0\t0\t1\t0\t0\t\t\t".as_slice(), true),
        (b"bad", false),
        // Mouse flags alone, as before cursor restore, are not a complete boundary.
        (b"0\t1\t0\t1\t0", false),
    ] {
        let mut client = SessionClient::new(200);
        begin(&mut client);
        client.handle_event(response(&[flags], error));
        if error {
            // The same-group capture has no reply. A later standalone command
            // must still consume its own tag, not a phantom capture tag.
            client.push(&mut Vec::new(), "send-keys -t %0 -H 78".into(), Tag::Input);
            client.handle_event(response(&[], false));
        } else {
            client.handle_event(response(&[b"partial capture"], false));
        }
        assert!(!client.seed_complete());
        assert!(client.model().panes[&PaneId(0)].content.seed.is_empty());
        assert_eq!(client.drain_issues().len(), 1);
        assert_eq!(client.queue.in_flight(), 0);
        let mut commands = Vec::new();
        client.push_capture(&mut commands, PaneId(0));
        assert_eq!(commands.len(), 1);
        client.handle_event(response(
            &[b"1\t0\t0\t0\t1\t0\t0\t1\t0\t0\t1\tblock\t0"],
            false,
        ));
        client.handle_event(response(&[], true));
        assert!(!client.seed_complete());
        assert!(client.capture_modes.is_empty());
        client.push_capture(&mut Vec::new(), PaneId(0));
        client.handle_event(response(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t"], false));
        client.handle_event(response(&[b"complete"], false));
        assert!(client.seed_complete());
        assert_eq!(
            client.model().panes[&PaneId(0)].mouse_mode,
            Some(MouseMode::default())
        );
        assert_eq!(client.model().panes[&PaneId(0)].bracketed_paste, None);
        assert_eq!(
            client.model().panes[&PaneId(0)]
                .cursor
                .and_then(|c| c.style),
            None
        );
    }
}
