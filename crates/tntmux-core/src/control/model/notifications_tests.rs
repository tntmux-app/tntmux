use super::fixtures_tests::{
    capture_line, captured, checksummed, error_reply, reply, seeded_client, two_pane_client,
};
use super::{Issue, ModelChange, SessionClient};
use crate::control::frame::{Event, PaneId, SessionId, WindowId};

#[test]
fn server_zoom_keeps_all_panes_but_uses_visible_geometry() {
    let mut client = two_pane_client();
    let full = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let visible = checksummed("80x24,0,0,8");
    let commands = client.handle_event(Event::LayoutChange {
        window: WindowId(2),
        layout: full,
        visible_layout: Some(visible),
        flags: Some("Z".into()),
    });
    assert_eq!(client.model().panes.len(), 2);
    assert_eq!(client.model().pane_geom(PaneId(8)).unwrap().w, 80);
    assert_eq!(client.model().pane_geom(PaneId(7)).unwrap().w, 39);
    assert_eq!(commands, [capture_line(8, 200)]);
    captured(&mut client, &[b"zoomed"]);
    assert!(client.seed_complete());
    client.reset();
    assert!(client.drain_window_replies().is_empty());
}

#[test]
fn flag_only_layout_notifications_do_not_invalidate_renderers() {
    for zoomed in [false, true] {
        let mut client = two_pane_client();
        let full = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
        let visible = if zoomed {
            checksummed("80x24,0,0,8")
        } else {
            full.clone()
        };
        if zoomed {
            let (_, changes) = client.handle_event_with_changes(Event::LayoutChange {
                window: WindowId(2),
                layout: full.clone(),
                visible_layout: Some(visible.clone()),
                flags: Some("Z".into()),
            });
            assert_eq!(
                changes,
                [ModelChange::LayoutChanged {
                    window: WindowId(2)
                }]
            );
            captured(&mut client, &[b"zoomed"]);
        }
        let contents = client.model().panes.clone();
        let (commands, changes) = client.handle_event_with_changes(Event::LayoutChange {
            window: WindowId(2),
            layout: full,
            visible_layout: Some(visible),
            flags: Some("*".into()),
        });
        assert!(commands.is_empty(), "no unchanged pane recaptures");
        assert!(
            changes.is_empty(),
            "no renderer invalidation for flags alone"
        );
        assert_eq!(client.model().panes, contents);
        assert!(client.seed_complete());
    }
}

#[test]
fn unchanged_zoom_refresh_does_not_recapture_hidden_panes() {
    let mut client = two_pane_client();
    let full = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let visible = checksummed("80x24,0,0,8");
    client.handle_event(Event::LayoutChange {
        window: WindowId(2),
        layout: full.clone(),
        visible_layout: Some(visible.clone()),
        flags: Some("Z".into()),
    });
    captured(&mut client, &[b"zoomed"]);
    assert!(client.seed_complete());
    client.size_window(19, WindowId(2), Some((80, 24)));
    client.handle_event(reply(&[]));
    let row = format!("@2\t2\t1\t{full}\t{visible}\twork");
    assert!(client.handle_event(reply(&[row.as_bytes()])).is_empty());
    assert!(client.seed_complete());
    assert_eq!(client.model().panes[&PaneId(7)].content.seed, [b"left"]);
    assert_eq!(client.model().panes[&PaneId(8)].content.seed, [b"zoomed"]);
    assert_eq!(client.drain_window_replies()[0].result, Ok((80, 24)));
}

#[test]
fn typed_changes_are_atomic_per_event_and_opt_in() {
    let (mut c, _) = seeded_client();
    let (commands, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"delta".to_vec(),
    });
    assert!(commands.is_empty());
    assert_eq!(
        changes,
        vec![ModelChange::PaneDelta {
            pane: PaneId(0),
            bytes: b"delta".to_vec(),
        }]
    );

    // State-only users pay no retained-event cost.
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"discarded event copy".to_vec(),
    });
    assert!(c.changes.is_empty());
    assert!(
        c.model().panes[&PaneId(0)]
            .content
            .deltas
            .ends_with(b"discarded event copy")
    );
}

#[test]
fn layout_change_adopts_new_pane_and_drops_killed() {
    let (mut c, _) = seeded_client();
    // %1 killed, %2 born (split): one notification each.
    let shrunk = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,2}");
    let cmds = c.handle_event(Event::LayoutChange {
        window: WindowId(0),
        layout: shrunk,
        visible_layout: None,
        flags: None,
    });
    assert!(!c.model().panes.contains_key(&PaneId(1)), "killed pane");
    assert!(c.model().panes.contains_key(&PaneId(2)), "adopted pane");
    assert_eq!(cmds.len(), 1, "exactly one capture: {cmds:?}");
    assert_eq!(cmds[0], capture_line(2, 200));
    assert!(!c.seed_complete());
    let sent = captured(&mut c, &[b"fresh pane"]);
    assert!(sent.is_empty());
    assert!(c.seed_complete());
    assert_eq!(
        c.model().panes[&PaneId(2)].content.seed,
        vec![b"fresh pane"]
    );
}

#[test]
fn window_add_triggers_refresh_and_close_drops_state() {
    let (mut c, _) = seeded_client();
    let cmds = c.handle_event(Event::WindowAdd {
        window: WindowId(1),
    });
    assert_eq!(cmds.len(), 2, "list-windows + list-panes: {cmds:?}");

    // Reply: both windows, second with one pane.
    let l0 = checksummed("80x24,0,0{40x24,0,0,0,39x24,41,0,1}");
    let l1 = checksummed("80x24,0,0,4");
    let w0 = format!("@0\t0\t0\t{l0}\t{l0}\tmain");
    let w1 = format!("@1\t1\t1\t{l1}\t{l1}\tfresh");
    let mut sent = c.handle_event(reply(&[w0.as_bytes(), w1.as_bytes()]));
    sent.extend(c.handle_event(reply(&[b"%0\t@0\t\t", b"%1\t@0\t\t", b"%4\t@1\t\t"])));
    // Only the NEW pane gets a capture; %0/%1 keep their content.
    assert_eq!(sent, [capture_line(4, 200)]);
    assert_eq!(
        c.model().panes[&PaneId(0)].content.seed,
        vec![b"pane zero line"]
    );

    captured(&mut c, &[b""]); // capture %4
    assert!(c.seed_complete());

    // Typed close for @1; real tmux's unlinked close for @0.
    c.handle_event(Event::WindowClose {
        window: WindowId(1),
    });
    assert!(!c.model().windows.contains_key(&WindowId(1)));
    assert!(!c.model().panes.contains_key(&PaneId(4)));
    c.handle_event(Event::Unknown {
        line: b"%unlinked-window-close @0".to_vec(),
    });
    assert!(c.model().windows.is_empty());
    assert!(c.model().panes.is_empty());
}

#[test]
fn renames_and_active_window_tracking() {
    let (mut c, _) = seeded_client();
    c.handle_event(Event::SessionChanged {
        session: SessionId(0),
        name: b"live".to_vec(),
    });
    c.handle_event(Event::SessionRenamed {
        session: SessionId(0),
        name: "attaché ☃".as_bytes().to_vec(),
    });
    assert_eq!(
        c.model().session,
        Some((SessionId(0), "attaché ☃".as_bytes().to_vec()))
    );
    c.handle_event(Event::WindowRenamed {
        window: WindowId(0),
        name: b"tab\tin\tname".to_vec(),
    });
    assert_eq!(c.model().windows[&WindowId(0)].name, b"tab\tin\tname");
    c.handle_event(Event::SessionWindowChanged {
        session: SessionId(0),
        window: WindowId(0),
    });
    assert!(c.model().windows[&WindowId(0)].active);
}

#[test]
fn malformed_lines_and_errors_surface_as_issues() {
    let mut c = SessionClient::new(200);
    c.start_seed();
    c.handle_event(reply(&[b"no session sigil"])); // bad session line
    // list-windows with one bad line among good ones.
    let good = checksummed("80x24,0,0,0");
    let w = format!("@0\t0\t1\t{good}\t{good}\tok");
    let bad_layout = b"@1\t1\t0\tzzzz,80x24,0,0,1\tzzzz,80x24,0,0,1\tbroken".to_vec();
    c.handle_event(reply(&[
        w.as_bytes(),
        b"not a window line at all",
        b"@2\t2\t9\tnope",
        &bad_layout,
    ]));
    c.handle_event(reply(&[b"%0\t@0\t\t", b"junk", b"%9\t%9\t\t"])); // list-panes
    c.handle_event(error_reply()); // the title subscription fails
    c.handle_event(reply(&[])); // the program subscription
    captured(&mut c, &[b"x"]); // capture %0

    let issues = c.drain_issues();
    assert_eq!(
        issues
            .iter()
            .filter(|i| matches!(i, Issue::CommandFailed { .. }))
            .count(),
        1
    );
    assert_eq!(
        issues
            .iter()
            .filter(|i| matches!(i, Issue::BadFormatLine { .. }))
            .count(),
        5
    );
    assert_eq!(
        issues
            .iter()
            .filter(|i| matches!(i, Issue::BadLayout { .. }))
            .count(),
        1
    );
    // The good window/pane still landed; bad-layout window exists
    // without geometry.
    assert_eq!(c.model().panes[&PaneId(0)].content.seed, vec![b"x"]);
    assert!(c.model().windows.contains_key(&WindowId(1)));
    assert_eq!(c.model().windows[&WindowId(1)].layout, None);
    assert!(c.drain_issues().is_empty(), "drain drains");
}

#[test]
fn orphan_reply_and_unknown_notifications_survive() {
    let mut c = SessionClient::new(200);
    c.handle_event(reply(&[b"nobody asked"]));
    assert_eq!(c.drain_issues(), vec![Issue::OrphanReply]);
    let cmds = c.handle_event(Event::Unknown {
        line: b"%sessions-changed".to_vec(),
    });
    assert!(cmds.is_empty());
    let cmds = c.handle_event(Event::Unknown {
        line: b"%unlinked-window-add @7".to_vec(),
    });
    assert_eq!(cmds.len(), 2, "structure refresh: {cmds:?}");
}

#[test]
fn output_for_unknown_pane_ignored() {
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Output {
        pane: PaneId(99),
        data: b"ghost".to_vec(),
    });
    assert!(
        c.model()
            .panes
            .values()
            .all(|p| p.content.deltas.is_empty())
    );
}

#[test]
fn passthrough_wrappers_unwrap_across_events_and_restart_with_each_seed() {
    let (mut c, _) = seeded_client();
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"a\x1bPtm".to_vec(),
    });
    assert_eq!(
        changes,
        vec![ModelChange::PaneDelta {
            pane: PaneId(0),
            bytes: b"a".to_vec()
        }]
    );
    // A chunk that only extends a held prefix publishes nothing.
    let (_, changes) = c.handle_event_with_changes(Event::Output {
        pane: PaneId(0),
        data: b"ux;".to_vec(),
    });
    assert!(changes.is_empty());
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"\x1b\x1b]52;c;aGk=\x07\x1b\\b".to_vec(),
    });
    assert_eq!(
        c.model().panes[&PaneId(0)].content.deltas,
        b"a\x1b]52;c;aGk=\x07b"
    );
    // A reseed starts the stream afresh: a held prefix never leaks into it.
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"\x1bPtmux;".to_vec(),
    });
    let mut commands = Vec::new();
    c.seeded.remove(&PaneId(0));
    c.push_capture(&mut commands, PaneId(0));
    captured(&mut c, &[b"fresh"]);
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"\x1b\x1b".to_vec(),
    });
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"[1m".to_vec(),
    });
    assert_eq!(c.model().panes[&PaneId(0)].content.deltas, b"\x1b\x1b[1m");
}
