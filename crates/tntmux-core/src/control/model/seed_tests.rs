use super::fixtures_tests::{
    MODES, capture_line, captured, checksummed, error_reply, reply, seed_canned, seeded_client,
    subscribed, text_lines, visibility_client,
};
use super::{Issue, MAX_PANE_DELTA_BYTES, ModelChange, SNAPSHOT_RECAPTURE_BYTES, SessionClient};
use crate::control::frame::{Event, PaneId, SessionId, WindowId};
use std::collections::BTreeSet;

#[test]
fn seed_sequence_builds_model() {
    let (c, sent) = seeded_client();
    assert_eq!(sent.len(), 7, "commands: {sent:?}");
    assert!(sent[0].starts_with("display-message -p"));
    assert!(sent[1].starts_with("list-windows -F"));
    assert!(sent[2].starts_with("list-panes -s -F"));
    assert!(sent[3].starts_with("refresh-client -B 'tntmux-ptitle:%*:"));
    assert!(sent[4].starts_with("refresh-client -B 'tntmux-pcmd:%*:"));
    assert_eq!(sent[5], capture_line(0, 200));
    assert_eq!(sent[6], capture_line(1, 200));

    let m = c.model();
    assert_eq!(m.session, Some((SessionId(0), b"canned".to_vec())));
    assert_eq!(m.windows.len(), 1);
    assert_eq!(m.windows[&WindowId(0)].name, b"main");
    assert!(m.windows[&WindowId(0)].active);
    assert_eq!(m.panes.len(), 2);
    assert_eq!(m.panes[&PaneId(0)].content.seed, vec![b"pane zero line"]);
    assert_eq!(m.pane_geom(PaneId(1)).unwrap().x, 41);
}

#[test]
fn pre_capture_output_dropped_post_capture_applied() {
    let mut c = SessionClient::new(200);
    let mut sent = c.start_seed();
    let layout = checksummed("80x24,0,0,0");
    let window_line = format!("@0\t0\t1\t{layout}\t{layout}\tw");

    sent.extend(c.handle_event(reply(&[b"$0\t123\t100\t101\tcanned"])));
    sent.extend(c.handle_event(reply(&[window_line.as_bytes()])));
    // Output BEFORE the capture reply: already inside the capture,
    // must be dropped.
    sent.extend(c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"EARLY".to_vec(),
    }));
    sent.extend(c.handle_event(reply(&[b"%0\t@0\t\t"])));
    subscribed(&mut c);
    sent.extend(c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"STILL EARLY".to_vec(),
    }));
    sent.extend(captured(&mut c, &[b"snapshot"]));
    // Output AFTER the capture reply: a real delta.
    sent.extend(c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b" tail".to_vec(),
    }));

    let content = &c.model().panes[&PaneId(0)].content;
    assert_eq!(content.seed, vec![b"snapshot".to_vec()]);
    assert_eq!(content.deltas, b" tail");
    assert_eq!(text_lines(content), vec![b"snapshot tail".to_vec()]);
}

#[test]
fn seed_replays_are_deterministic() {
    let (a, _) = seeded_client();
    let (b, _) = seeded_client();
    assert_eq!(a.model(), b.model());

    // Reset + identical replay on the SAME client too (reconnect).
    let (mut c, _) = seeded_client();
    c.reset();
    seed_canned(&mut c);
    assert_eq!(c.model(), a.model());
}

#[test]
fn fifty_window_seed() {
    let mut c = SessionClient::new(10);
    c.start_seed();
    c.handle_event(reply(&[b"$1\t123\t100\t101\tbig"]));
    let mut window_lines: Vec<Vec<u8>> = Vec::new();
    let mut pane_lines: Vec<Vec<u8>> = Vec::new();
    for i in 0..50u64 {
        let body = format!("200x50,0,0,{i}");
        let l = checksummed(&body);
        window_lines
            .push(format!("@{i}\t{i}\t{}\t{l}\t{l}\twin {i}", u8::from(i == 0)).into_bytes());
        pane_lines.push(format!("%{i}\t@{i}\t\t").into_bytes());
    }
    let refs: Vec<&[u8]> = window_lines.iter().map(Vec::as_slice).collect();
    let captures = c.handle_event(reply(&refs));
    // Panes are adopted straight from the listed layouts; the
    // later list-panes reply must not double-issue captures.
    assert_eq!(captures.len(), 50);
    let refs: Vec<&[u8]> = pane_lines.iter().map(Vec::as_slice).collect();
    let captures = c.handle_event(reply(&refs));
    assert!(captures.is_empty(), "{captures:?}");
    subscribed(&mut c);
    for _ in 0..50 {
        captured(&mut c, &[b"seed"]);
    }
    assert!(c.seed_complete());
    assert_eq!(c.model().windows.len(), 50);
    assert_eq!(c.model().panes.len(), 50);
    assert!(c.drain_issues().is_empty());
}

#[test]
fn capture_error_leaves_pane_unseeded_not_wedged() {
    let mut c = SessionClient::new(200);
    c.start_seed();
    let layout = checksummed("80x24,0,0,0");
    let w = format!("@0\t0\t1\t{layout}\t{layout}\tw");
    c.handle_event(reply(&[b"$0\t123\t100\t101\ts"]));
    c.handle_event(reply(&[w.as_bytes()]));
    c.handle_event(reply(&[b"%0\t@0\t\t"]));
    subscribed(&mut c);
    c.handle_event(reply(&[MODES]));
    c.handle_event(error_reply()); // capture-pane failed
    assert!(!c.seed_complete(), "unseeded pane still outstanding");
    assert!(c.drain_issues().contains(&Issue::CommandFailed {
        command: "capture-pane"
    }));
    // The pane dying then cleans up via the close notification.
    c.handle_event(Event::Unknown {
        line: b"%unlinked-window-close @0".to_vec(),
    });
    assert!(c.seed_complete());
}

#[test]
fn delta_overflow_keeps_subscribers_in_sync_and_bounds_memory() {
    let (mut c, _) = seeded_client();
    // Feed just over the cap in 64 KiB events.
    let chunk = vec![b'x'; 64 * 1024];
    let mut fed = 0usize;
    let mut reseed_cmds = Vec::new();
    let mut reseed_changes = Vec::new();
    while fed <= MAX_PANE_DELTA_BYTES {
        (reseed_cmds, reseed_changes) = c.handle_event_with_changes(Event::Output {
            pane: PaneId(0),
            data: chunk.clone(),
        });
        fed += chunk.len();
        let len = c.model().panes[&PaneId(0)].content.deltas.len();
        assert!(len <= MAX_PANE_DELTA_BYTES, "delta log must stay bounded");
    }
    assert_eq!(reseed_cmds, [capture_line(0, 200)], "overflow re-captures");
    // Subscribers get the overflowing chunk itself and no session-wide resync.
    assert_eq!(
        reseed_changes,
        vec![ModelChange::PaneDelta {
            pane: PaneId(0),
            bytes: chunk.clone()
        }]
    );
    let content = &c.model().panes[&PaneId(0)].content;
    assert!(content.seed.is_empty() && content.deltas.is_empty());

    // More flood while the capture is in flight: the capture holds it for the
    // model (not logged), and subscribers still receive it.
    let (commands, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"in flight".to_vec(),
    });
    assert!(commands.is_empty());
    assert_eq!(
        changes,
        vec![ModelChange::PaneDelta {
            pane: PaneId(0),
            bytes: b"in flight".to_vec()
        }]
    );
    assert!(c.model().panes[&PaneId(0)].content.deltas.is_empty());
    captured(&mut c, &[b"fresh snapshot"]);
    assert!(c.seed_complete());
    // Post-capture deltas are logged and forwarded again.
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b" tail".to_vec(),
    });
    assert_eq!(
        changes,
        vec![ModelChange::PaneDelta {
            pane: PaneId(0),
            bytes: b" tail".to_vec()
        }]
    );
    assert_eq!(
        text_lines(&c.model().panes[&PaneId(0)].content),
        vec![b"fresh snapshot tail".to_vec()]
    );
    assert!(c.drain_issues().is_empty());
}

#[test]
fn a_snapshot_recaptures_a_pane_whose_log_outgrew_its_seed() {
    let (mut c, _) = seeded_client();
    let delta = |bytes: &[u8]| ModelChange::PaneDelta {
        pane: PaneId(0),
        bytes: bytes.to_vec(),
    };
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: vec![b'x'; SNAPSHOT_RECAPTURE_BYTES],
    });
    assert!(
        c.compact_for_snapshot(None).is_empty(),
        "a short log replays as it is"
    );
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"y".to_vec(),
    });
    let commands = c.compact_for_snapshot(None);
    assert_eq!(commands, [capture_line(0, 200)], "only the long log");
    assert!(!c.seed_complete(), "the snapshot waits for the capture");
    // Subscribers stay in sync while it is in flight; the capture holds that
    // output for the model.
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"in flight".to_vec(),
    });
    assert_eq!(changes, [delta(b"in flight")]);
    c.handle_event(reply(&[MODES]));
    let (_, changes) = c.handle_event_with_changes(reply(&[b"fresh"]));
    assert!(changes.is_empty(), "{changes:?}");
    assert!(c.seed_complete());
    let content = &c.model().panes[&PaneId(0)].content;
    assert_eq!(content.seed, [b"fresh".to_vec()]);
    assert!(content.deltas.is_empty());
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b" tail".to_vec(),
    });
    assert_eq!(changes, [delta(b" tail")]);
    assert!(c.compact_for_snapshot(None).is_empty());
    assert!(c.drain_issues().is_empty());
}

#[test]
fn snapshot_compaction_keeps_logs_shorter_than_their_seed_and_stays_in_scope() {
    let long = vec![b'x'; SNAPSHOT_RECAPTURE_BYTES + 1];
    let fed = || {
        let mut c = visibility_client();
        // Pane 1's seed is longer than its log, so the log is cheaper to replay.
        c.model.panes.get_mut(&PaneId(1)).unwrap().content.seed =
            vec![vec![b's'; SNAPSHOT_RECAPTURE_BYTES + 2]];
        for pane in [0, 1, 2] {
            c.handle_event(Event::Output {
                pane: PaneId(pane),
                data: long.clone(),
            });
        }
        c
    };
    let captured = |commands: Vec<String>| -> Vec<String> {
        commands
            .iter()
            .map(|command| command.rsplit(" -t ").next().unwrap().trim().to_string())
            .collect()
    };
    let mut c = fed();
    assert_eq!(captured(c.compact_for_snapshot(Some(WindowId(1)))), ["%2"]);
    assert_eq!(captured(c.compact_for_snapshot(Some(WindowId(0)))), ["%0"]);
    let mut c = fed();
    assert_eq!(captured(c.compact_for_snapshot(None)), ["%0", "%2"]);
    // Hidden or suspended panes keep their logs: their next viewer re-captures.
    let mut c = fed();
    c.output_refresh_pending = true;
    assert!(c.compact_for_snapshot(None).is_empty());
    let mut c = fed();
    c.output_windows = Some(BTreeSet::from([WindowId(1)]));
    c.output_suspended.insert(PaneId(2));
    assert!(c.compact_for_snapshot(None).is_empty());
    assert_eq!(c.model().panes[&PaneId(0)].content.deltas.len(), long.len());
    assert!(c.seeded.contains(&PaneId(0)) && c.seeded.contains(&PaneId(2)));
}

#[test]
fn delta_overflow_without_a_capture_resyncs_subscribers() {
    let (mut c, _) = seeded_client();
    // A pending output refresh defers every capture: subscribers reseed instead.
    c.output_refresh_pending = true;
    let chunk = vec![b'x'; 64 * 1024];
    let mut changes = Vec::new();
    let mut fed = 0usize;
    while fed <= MAX_PANE_DELTA_BYTES {
        (_, changes) = c.handle_event_with_changes(Event::Output {
            pane: PaneId(0),
            data: chunk.clone(),
        });
        fed += chunk.len();
    }
    assert_eq!(
        changes,
        vec![
            ModelChange::PaneDelta {
                pane: PaneId(0),
                bytes: chunk.clone()
            },
            ModelChange::ResyncRequired { pane: PaneId(0) }
        ]
    );
    // Nothing is forwarded for an unseeded pane with no capture in flight.
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"later".to_vec(),
    });
    assert!(changes.is_empty());
}

#[test]
fn delta_overflow_recaptures_that_fail_or_miss_output_resync_subscribers() {
    fn overflowed() -> SessionClient {
        let (mut c, _) = seeded_client();
        let chunk = vec![b'x'; 64 * 1024];
        let mut fed = 0usize;
        while fed <= MAX_PANE_DELTA_BYTES {
            c.handle_event(Event::Output {
                pane: PaneId(0),
                data: chunk.clone(),
            });
            fed += chunk.len();
        }
        assert!(c.recapturing.contains(&PaneId(0)) && c.capture_pending.contains(&PaneId(0)));
        c
    }
    let resynced = |changes: &[ModelChange]| {
        changes.contains(&ModelChange::ResyncRequired { pane: PaneId(0) })
    };

    // A failed capture, or its failed modes query: the model has no copy of the pane, so
    // subscribers reseed.
    for modes_answered in [false, true] {
        let mut c = overflowed();
        if modes_answered {
            c.handle_event(reply(&[MODES]));
        }
        let (_, changes) = c.handle_event_with_changes(error_reply());
        assert_eq!(
            changes,
            vec![ModelChange::ResyncRequired { pane: PaneId(0) }]
        );
        assert!(c.recapturing.is_empty());
        let (_, changes) = c.handle_event_with_changes(Event::Output {
            pane: PaneId(0),
            data: b"later".to_vec(),
        });
        assert!(changes.is_empty());
    }

    // tmux discarded output while the pane was paused; its subscribers missed it.
    let mut c = overflowed();
    c.handle_event(Event::Pause { pane: PaneId(0) });
    let (_, changes) = c.handle_event_with_changes(Event::Continue { pane: PaneId(0) });
    assert_eq!(
        changes,
        vec![
            ModelChange::ResyncRequired { pane: PaneId(0) },
            ModelChange::PaneContinued { pane: PaneId(0) }
        ]
    );

    // A reply that is not applied leaves the pane unseeded: a shown pane's
    // subscribers reseed, while a hidden pane's next viewer gets a snapshot anyway.
    let mut c = overflowed();
    c.output_refresh_pending = true;
    c.handle_event(reply(&[MODES]));
    let (_, changes) = c.handle_event_with_changes(reply(&[b"late"]));
    assert!(resynced(&changes), "{changes:?}");
    assert!(c.recapturing.is_empty());
    let mut c = overflowed();
    c.output_windows = Some(BTreeSet::from([WindowId(9)]));
    c.handle_event(reply(&[MODES]));
    let (_, changes) = c.handle_event_with_changes(reply(&[b"late"]));
    assert!(!resynced(&changes), "{changes:?}");
    assert!(c.recapturing.is_empty() && !c.seeded.contains(&PaneId(0)));
}
