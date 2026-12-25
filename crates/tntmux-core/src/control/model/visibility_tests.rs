use super::fixtures_tests::{
    MODES, answer, capture_line, captured, checksummed, error_reply, reply, seeded_client,
    text_lines, visibility_client,
};
use super::rows::parse_pane_command;
use crate::control::frame::{Event, PaneId, WindowId};
use std::collections::BTreeSet;

#[test]
fn visibility_pauses_only_unwanted_panes_and_resume_has_fresh_capture_barrier() {
    let mut client = visibility_client();
    let sibling_before = client.model.panes[&PaneId(0)].clone();
    let visible = Some(BTreeSet::from([WindowId(0)]));
    assert_eq!(
        client.set_output_windows(visible.clone()),
        ["refresh-client -A '%2:pause'\n"]
    );
    assert!(
        client.set_output_windows(visible).is_empty(),
        "unchanged demand is free"
    );
    let (_, changes) = client.handle_event_with_changes(Event::Output {
        pane: PaneId(2),
        data: b"hidden/in-flight".to_vec(),
    });
    assert!(
        changes.is_empty(),
        "even already queued hidden output is not published"
    );
    assert!(
        client.continue_pane(PaneId(2)).is_empty(),
        "flow-control auto-resume cannot defeat visibility"
    );
    client.handle_event(reply(&[]));
    assert!(
        client.seed_complete(),
        "dormant content must not wedge snapshots"
    );
    assert!(client.model.panes[&PaneId(2)].paused);
    // The capture goes in the same batch, after the continue.
    assert_eq!(
        client.set_output_windows(Some(BTreeSet::from([WindowId(0), WindowId(1)]))),
        [
            "refresh-client -A '%2:continue'\n".to_string(),
            capture_line(2, 200)
        ]
    );
    let (capture, changes) = client.handle_event_with_changes(reply(&[]));
    assert!(
        capture.is_empty(),
        "the continue's reply asks for nothing more"
    );
    assert!(
        changes.is_empty(),
        "resuming one tile must not reset its visible sibling"
    );
    assert!(!client.seed_complete());
    assert!(
        client
            .handle_event_with_changes(Event::Output {
                pane: PaneId(2),
                data: b"before-capture".to_vec()
            })
            .1
            .is_empty()
    );
    captured(&mut client, &[b"fresh state"]);
    assert!(client.seed_complete());
    client.handle_event(Event::Output {
        pane: PaneId(2),
        data: b" after".to_vec(),
    });
    assert_eq!(
        text_lines(&client.model.panes[&PaneId(2)].content),
        [b"fresh state after".to_vec()]
    );
    assert_eq!(client.model.panes[&PaneId(0)], sibling_before);
}

#[test]
fn visibility_idle_stops_subscriptions_and_defers_queries_captures_until_resume() {
    let (mut client, _) = seeded_client();
    let idle = client.set_output_windows(Some(BTreeSet::new()));
    // Every pane pauses before `no-output`: tmux 3.2a-3.6 strand output
    // queued when `no-output` is set, and the stream stops for good.
    assert_eq!(
        idle,
        [
            "refresh-client -A '%0:pause'\n",
            "refresh-client -A '%1:pause'\n",
            "refresh-client -f no-output\n",
            "refresh-client -B tntmux-ptitle\n",
            "refresh-client -B tntmux-pcmd\n",
        ]
    );
    for _ in idle {
        assert!(client.handle_event(reply(&[])).is_empty());
    }
    assert!(
        client
            .handle_event(Event::WindowAdd {
                window: WindowId(4)
            })
            .is_empty()
    );
    let layout = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,3}");
    let changes = client.handle_event(Event::LayoutChange {
        window: WindowId(0),
        layout: layout.clone(),
        visible_layout: None,
        flags: None,
    });
    assert_eq!(
        changes,
        ["refresh-client -A '%3:pause'\n"],
        "new dormant panes are paused, never captured"
    );
    client.handle_event(reply(&[]));
    assert!(client.seed_complete());
    let wake = client.set_output_windows(Some(BTreeSet::from([WindowId(0)])));
    assert_eq!(wake.len(), 2);
    assert!(wake[0].starts_with("list-windows"));
    assert!(wake[1].starts_with("list-panes"));
    assert!(!client.seed_complete());
    let row = format!("@0\t0\t1\t{layout}\t{layout}\tmain");
    assert!(client.handle_event(reply(&[row.as_bytes()])).is_empty());
    let commands = client.handle_event(reply(&[
        b"%0\t@0\t0 bash\tnew title",
        b"%3\t@0\t0 vim\tother title",
    ]));
    // A structure refresh gives each pane's program, as it does its title.
    assert_eq!(
        client.model().panes[&PaneId(3)].command,
        parse_pane_command(b"0 vim")
    );
    assert_eq!(client.model().panes[&PaneId(3)].title, b"other title");
    assert_eq!(
        commands
            .iter()
            .filter(|line| line.contains(":continue"))
            .count(),
        2
    );
    assert_eq!(
        commands
            .iter()
            .filter(|line| line.contains("; capture-pane"))
            .count(),
        2
    );
    assert!(
        commands
            .iter()
            .any(|line| line == "refresh-client -f !no-output\n")
    );
    assert!(
        commands
            .iter()
            .any(|line| line.contains("tntmux-ptitle:%*:"))
    );
    assert!(commands.iter().any(|line| line.contains("tntmux-pcmd:%*:")));
    for command in commands {
        if command.contains("; capture-pane") {
            assert!(captured(&mut client, &[b"latest"]).is_empty());
        } else {
            assert!(client.handle_event(reply(&[])).is_empty());
        }
    }
    assert!(client.seed_complete());
    assert!(!client.model.panes.contains_key(&PaneId(1)));
    assert_eq!(client.model.panes[&PaneId(0)].title, b"new title");
    assert_eq!(client.model.panes[&PaneId(3)].content.seed, [b"latest"]);
}

#[test]
fn wake_resets_no_output_first_then_pauses_hidden_panes_again() {
    let mut client = visibility_client();
    let shown = Some(BTreeSet::from([WindowId(0)]));
    for command in client.set_output_windows(shown.clone()) {
        assert_eq!(command, "refresh-client -A '%2:pause'\n");
        client.handle_event(reply(&[]));
    }
    // Background: the whole client goes quiet.
    for _ in client.set_output_windows(Some(BTreeSet::new())) {
        client.handle_event(reply(&[]));
    }
    let wake = client.set_output_windows(shown);
    assert_eq!(wake.len(), 2);
    let main = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,1}");
    let sibling = checksummed("80x24,0,0,2");
    let windows = [
        format!("@0\t0\t1\t{main}\t{main}\tmain"),
        format!("@1\t1\t0\t{sibling}\t{sibling}\tsibling"),
    ];
    let rows: Vec<&[u8]> = windows.iter().map(|row| row.as_bytes()).collect();
    assert!(client.handle_event(reply(&rows)).is_empty());
    let commands = client.handle_event(reply(&[b"%0\t@0\t\t", b"%1\t@0\t\t", b"%2\t@1\t\t"]));
    let at = |wanted: &str| {
        commands
            .iter()
            .position(|line| line == wanted)
            .unwrap_or_else(|| panic!("{wanted:?} missing from {commands:?}"))
    };
    // `!no-output` clears tmux's per-pane pauses, so the hidden pane is
    // paused again after it, and the shown panes continue after it.
    let reset = at("refresh-client -f !no-output\n");
    assert!(reset < at("refresh-client -A '%2:pause'\n"));
    assert!(reset < at("refresh-client -A '%0:continue'\n"));
    assert!(reset < at("refresh-client -A '%1:continue'\n"));
    assert!(!commands.iter().any(|line| line.contains("%2:continue")));
    let captures: Vec<_> = commands
        .iter()
        .filter(|line| line.contains("; capture-pane"))
        .collect();
    assert_eq!(captures, [&capture_line(0, 200), &capture_line(1, 200)]);
    assert!(answer(&mut client, &commands, b"latest").is_empty());
    assert!(client.seed_complete());
    assert!(client.model.panes[&PaneId(2)].paused);
    assert!(!client.model.panes[&PaneId(0)].paused);
}

#[test]
fn visibility_rejected_commands_fail_freshness_and_latest_hidden_intent_wins() {
    let mut client = visibility_client();
    client.set_output_windows(Some(BTreeSet::from([WindowId(0)])));
    client.handle_event(error_reply());
    assert!(client.output_error().is_some());
    // A retry re-confirms the policy rather than trusting the rejected pause.
    assert!(!client.set_output_windows(Some(BTreeSet::new())).is_empty());
    assert!(client.output_error().is_none());

    let mut client = visibility_client();
    let visible = Some(BTreeSet::from([WindowId(0)]));
    client.set_output_windows(visible.clone());
    client.handle_event(error_reply());
    let retry = client.set_output_windows(visible);
    // tmux may still be streaming, and the refresh's `!no-output` would strand
    // queued output on tmux 3.2a-3.6: every pane pauses before it.
    assert_eq!(
        retry[..3],
        [
            "refresh-client -A '%0:pause'\n",
            "refresh-client -A '%1:pause'\n",
            "refresh-client -A '%2:pause'\n",
        ]
    );
    assert!(retry[3].starts_with("list-windows"), "{retry:?}");
    for _ in 0..3 {
        assert!(client.handle_event(reply(&[])).is_empty());
    }
    let main = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,1}");
    let sibling = checksummed("80x24,0,0,2");
    let first = format!("@0\t0\t1\t{main}\t{main}\tmain");
    let second = format!("@1\t1\t0\t{sibling}\t{sibling}\tsibling");
    assert!(
        client
            .handle_event(reply(&[first.as_bytes(), second.as_bytes()]))
            .is_empty()
    );
    let commands = client.handle_event(reply(&[b"%0\t@0\t\t", b"%1\t@0\t\t", b"%2\t@1\t\t"]));
    let at = |wanted: &str| {
        commands
            .iter()
            .position(|line| line == wanted)
            .unwrap_or_else(|| panic!("{wanted:?} missing from {commands:?}"))
    };
    assert!(
        at("refresh-client -f !no-output\n") < at("refresh-client -A '%2:pause'\n"),
        "retry must repeat the rejected pause, not just recapture visible panes"
    );
    assert!(at("refresh-client -f !no-output\n") < at("refresh-client -A '%0:continue'\n"));
    assert!(!commands.iter().any(|line| line.contains("%2:continue")));

    let mut client = visibility_client();
    client.set_output_windows(Some(BTreeSet::from([WindowId(0)])));
    client.handle_event(reply(&[]));
    client.set_output_windows(Some(BTreeSet::from([WindowId(0), WindowId(1)])));
    assert_eq!(
        client.set_output_windows(Some(BTreeSet::from([WindowId(0)]))),
        ["refresh-client -A '%2:pause'\n"]
    );
    assert!(
        client.handle_event(reply(&[])).is_empty(),
        "superseded continue must not capture or publish"
    );
    assert!(
        captured(&mut client, &[b"superseded"]).is_empty(),
        "its batched capture lands on a hidden pane and is dropped"
    );
    client.handle_event(reply(&[]));
    assert!(client.seed_complete());
    assert!(client.model.panes[&PaneId(2)].paused);
    assert!(
        client
            .handle_event_with_changes(Event::Output {
                pane: PaneId(2),
                data: b"late".to_vec()
            })
            .1
            .is_empty()
    );
}

#[test]
fn visibility_removed_pane_replies_do_not_poison_surviving_panes() {
    // A killed pane may still have a pause/continue/capture or grouped
    // input-mode query in flight. Every reply must drain normally while
    // the untouched visible sibling remains fresh and usable.
    for stage in 0..5 {
        let mut client = visibility_client();
        let sibling = client.model.panes[&PaneId(0)].clone();
        client.set_output_windows(Some(BTreeSet::from([WindowId(0)])));
        if stage > 0 {
            client.handle_event(reply(&[])); // pause ACK
            client.set_output_windows(Some(BTreeSet::from([WindowId(0), WindowId(1)])));
        }
        if stage >= 2 {
            client.handle_event(reply(&[])); // continue ACK; its capture was batched with it
        }
        match stage {
            3 => drop(client.handle_event(reply(&[MODES]))),
            4 => drop(client.handle_event(reply(&[b"invalid modes"]))),
            _ => {}
        }
        client.handle_event(Event::WindowClose {
            window: WindowId(1),
        });
        let pending = match stage {
            // The continue and its batched modes query are in flight (tmux skips the
            // capture after a failed query).
            1 => vec![error_reply(), error_reply()],
            4 => vec![reply(&[b"obsolete capture"])],
            // A pause, the modes query, or the capture after a valid one fails.
            _ => vec![error_reply()],
        };
        for pending_reply in pending {
            assert!(client.handle_event(pending_reply).is_empty());
        }
        assert!(
            client.output_error().is_none(),
            "removed-pane stage {stage} cannot fail a sibling's visibility"
        );
        assert!(
            client.seed_complete(),
            "stage {stage} drained every reply (including skipped grouped capture)"
        );
        assert_eq!(client.model.panes[&PaneId(0)], sibling);
        client.handle_event(Event::Output {
            pane: PaneId(0),
            data: b" live".to_vec(),
        });
        assert_eq!(
            text_lines(&client.model.panes[&PaneId(0)].content),
            [b"pane zero line live".to_vec()]
        );
    }
}

#[test]
fn visibility_existing_pane_capture_failure_and_client_flag_failure_remain_errors() {
    for modes_fail in [false, true] {
        let mut client = visibility_client();
        client.set_output_windows(Some(BTreeSet::from([WindowId(0)])));
        client.handle_event(reply(&[]));
        client.set_output_windows(Some(BTreeSet::from([WindowId(0), WindowId(1)])));
        client.handle_event(reply(&[]));
        if !modes_fail {
            client.handle_event(reply(&[MODES]));
        }
        client.handle_event(error_reply());
        assert!(
            client.output_error().is_some(),
            "existing pane requires successful capture/modes"
        );
    }
    let mut client = visibility_client();
    let idle = client.set_output_windows(Some(BTreeSet::new()));
    // The pauses go first and succeed; `no-output` itself fails.
    for command in idle {
        if command == "refresh-client -f no-output\n" {
            client.handle_event(error_reply());
            break;
        }
        client.handle_event(reply(&[]));
        assert!(client.output_error().is_none(), "{command}");
    }
    assert!(
        client.output_error().is_some(),
        "client-wide output flags must fail closed"
    );
}

#[test]
fn waking_after_the_shown_window_closed_keeps_the_client_quiet() {
    let mut client = visibility_client();
    let commands = client.set_output_windows(Some(BTreeSet::from([WindowId(1)])));
    assert!(answer(&mut client, &commands, b"fresh").is_empty());
    assert!(client.seed_complete());
    for _ in client.set_output_windows(Some(BTreeSet::new())) {
        client.handle_event(reply(&[]));
    }
    let wake = client.set_output_windows(Some(BTreeSet::from([WindowId(1)])));
    assert_eq!(wake.len(), 2);
    // Window @1 was closed while the client was quiet.
    let main = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,1}");
    let window = format!("@0\t0\t1\t{main}\t{main}\tmain");
    assert!(client.handle_event(reply(&[window.as_bytes()])).is_empty());
    let commands = client.handle_event(reply(&[b"%0\t@0\t\t", b"%1\t@0\t\t"]));
    assert!(
        !commands.iter().any(|line| line.contains("!no-output")
            || line.contains(":continue")
            || line.contains("capture-pane")),
        "{commands:?}"
    );
    for _ in commands {
        client.handle_event(reply(&[]));
    }
    assert!(client.seed_complete());
    assert!(client.output_idle);
}
