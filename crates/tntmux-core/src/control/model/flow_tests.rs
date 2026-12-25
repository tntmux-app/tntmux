use super::fixtures_tests::{
    answer, capture_line, captured, checksummed, error_reply, reply, seeded_client,
    visibility_client,
};
use super::{Issue, ModelChange};
use crate::control::frame::{Event, PaneId, WindowId};
use std::collections::BTreeSet;

#[test]
fn pause_and_continue_track_state_and_reseed() {
    let (mut c, _) = seeded_client();
    assert!(!c.model().panes[&PaneId(0)].paused);

    let cmds = c.handle_event(Event::Pause { pane: PaneId(0) });
    assert!(cmds.is_empty(), "pause alone sends nothing: {cmds:?}");
    assert!(c.model().panes[&PaneId(0)].paused);
    assert!(c.seed_complete(), "pause must not unseed anything");

    // The caller decides to resume. The `%continue` notification
    // lands INSIDE this command's reply block on a real stream
    // (opaque body), so the resume is derived from the reply.
    // The capture rides in the same batch, right after the continue.
    let sent = c.continue_pane(PaneId(0));
    assert_eq!(sent.len(), 2, "{sent:?}");
    assert_eq!(sent[0], "refresh-client -A '%0:continue'\n");
    assert_eq!(sent[1], capture_line(0, 200));
    let cmds = c.handle_event(reply(&[b"%continue %0"]));
    assert!(!c.model().panes[&PaneId(0)].paused);
    assert!(
        cmds.is_empty(),
        "exactly one capture, already sent: {cmds:?}"
    );
    assert!(!c.seed_complete());

    // If tmux ever delivers the standalone notification too, the
    // pending-capture guard keeps it to ONE capture.
    assert!(
        c.handle_event(Event::Continue { pane: PaneId(0) })
            .is_empty()
    );

    // Output racing ahead of the capture reply is pre-seed output:
    // inside the snapshot already, so it's dropped.
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b"RACED".to_vec(),
    });
    captured(&mut c, &[b"after pause"]);
    assert!(c.seed_complete());
    let content = &c.model().panes[&PaneId(0)].content;
    assert_eq!(content.seed, vec![b"after pause".to_vec()]);
    assert!(content.deltas.is_empty(), "raced output must be dropped");
    assert!(c.drain_issues().is_empty());
}

#[test]
fn standalone_echoes_of_our_visibility_commands_change_nothing() {
    // tmux 3.8 writes `%pause`/`%continue` for the client's own `-A` commands
    // as standalone notifications, before or after the reply.
    let mut client = visibility_client();
    for _ in client.set_output_windows(Some(BTreeSet::from([WindowId(0)]))) {
        client.handle_event(reply(&[]));
    }
    let switch = client.set_output_windows(Some(BTreeSet::from([WindowId(1)])));
    assert_eq!(
        switch,
        [
            "refresh-client -A '%0:pause'\n".to_string(),
            "refresh-client -A '%1:pause'\n".to_string(),
            "refresh-client -A '%2:continue'\n".to_string(),
            capture_line(2, 200),
        ]
    );
    for event in [
        Event::Pause { pane: PaneId(0) },
        Event::Continue { pane: PaneId(2) },
    ] {
        let (cmds, changes) = client.handle_event_with_changes(event);
        assert!(
            cmds.is_empty() && changes.is_empty(),
            "{cmds:?} {changes:?}"
        );
    }
    client.handle_event(reply(&[]));
    client.handle_event(reply(&[]));
    let capture = client.handle_event(reply(&[]));
    assert!(
        capture.is_empty(),
        "the capture went with the continue: {capture:?}"
    );
    // After the reply, its fresh capture is pending.
    let (cmds, changes) = client.handle_event_with_changes(Event::Continue { pane: PaneId(2) });
    assert!(
        cmds.is_empty() && changes.is_empty(),
        "{cmds:?} {changes:?}"
    );
    captured(&mut client, &[b"fresh"]);
    assert!(client.seed_complete());
    assert!(!client.model.panes[&PaneId(2)].paused);

    // Hidden and shown again within one round trip: the pause echo
    // arrives while both commands are in flight and pauses nothing.
    let both = Some(BTreeSet::from([WindowId(0), WindowId(1)]));
    let commands = client.set_output_windows(both.clone());
    assert!(answer(&mut client, &commands, b"fresh").is_empty());
    assert!(client.seed_complete());
    assert_eq!(
        client.set_output_windows(Some(BTreeSet::from([WindowId(0)]))),
        ["refresh-client -A '%2:pause'\n"]
    );
    assert_eq!(
        client.set_output_windows(both),
        [
            "refresh-client -A '%2:continue'\n".to_string(),
            capture_line(2, 200)
        ]
    );
    let (cmds, changes) = client.handle_event_with_changes(Event::Pause { pane: PaneId(2) });
    assert!(
        cmds.is_empty() && changes.is_empty(),
        "{cmds:?} {changes:?}"
    );
    assert!(client.drain_issues().is_empty());
}

#[test]
fn skipping_leaves_a_flow_control_pause_for_the_users_continue() {
    let (mut c, _) = seeded_client();
    // tmux's pause-after paused %0: the user sees `Continue output`.
    c.handle_event(Event::Pause { pane: PaneId(0) });
    assert!(c.model.panes[&PaneId(0)].paused);
    let paused = c.set_skipped_windows([WindowId(0)].into());
    assert_eq!(
        paused.len(),
        1,
        "only %1 is paused for the skip: {paused:?}"
    );
    assert!(paused[0].contains("'%1:pause'"), "{paused:?}");
    c.handle_event(reply(&[]));
    let resumed = c.set_skipped_windows(BTreeSet::new());
    assert!(
        resumed.iter().any(|line| line.contains("'%1:continue'"))
            && !resumed.iter().any(|line| line.contains("'%0:")),
        "ending the skip leaves %0 to the user: {resumed:?}"
    );
    assert!(c.model.panes[&PaneId(0)].paused);
    assert_eq!(
        c.continue_pane(PaneId(0)).len(),
        2,
        "the user's Continue still works"
    );
    // The client's own pause never reads as the user's: reset forgets the skip as well.
    c.set_skipped_windows([WindowId(0)].into());
    c.reset();
    assert!(c.skipped_windows.is_empty());
}

#[test]
fn a_user_continue_resumes_once_when_the_echo_follows_its_reply() {
    // The order tmux 3.8 produces: the reply, then the echo while the
    // fresh capture is pending.
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Pause { pane: PaneId(0) });
    assert_eq!(
        c.continue_pane(PaneId(0)).len(),
        2,
        "continue, then its capture"
    );
    let (cmds, changes) = c.handle_event_with_changes(reply(&[]));
    assert!(cmds.is_empty(), "{cmds:?}");
    assert_eq!(
        changes,
        [
            ModelChange::PaneContinued { pane: PaneId(0) },
            ModelChange::ResyncRequired { pane: PaneId(0) }
        ]
    );
    let (cmds, changes) = c.handle_event_with_changes(Event::Continue { pane: PaneId(0) });
    assert!(
        cmds.is_empty() && changes.is_empty(),
        "{cmds:?} {changes:?}"
    );
}

#[test]
fn a_foreign_continue_during_a_pending_capture_only_clears_the_pause() {
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Pause { pane: PaneId(0) });
    // A capture for another reason is pending when another client
    // continues the pane: that capture covers the discarded output.
    c.capture_pending.insert(PaneId(0));
    let (cmds, changes) = c.handle_event_with_changes(Event::Continue { pane: PaneId(0) });
    assert!(cmds.is_empty(), "{cmds:?}");
    assert_eq!(changes, [ModelChange::PaneContinued { pane: PaneId(0) }]);
    assert!(!c.model.panes[&PaneId(0)].paused);
}

#[test]
fn a_flow_control_pause_still_resumes_once_when_the_echo_comes_first() {
    let (mut c, _) = seeded_client();
    let (_, changes) = c.handle_event_with_changes(Event::Pause { pane: PaneId(0) });
    assert_eq!(changes, [ModelChange::PanePaused { pane: PaneId(0) }]);
    c.continue_pane(PaneId(0));
    let (cmds, changes) = c.handle_event_with_changes(Event::Continue { pane: PaneId(0) });
    assert!(
        cmds.is_empty() && changes.is_empty(),
        "{cmds:?} {changes:?}"
    );
    let (cmds, changes) = c.handle_event_with_changes(reply(&[]));
    assert!(
        cmds.is_empty(),
        "the capture went with the continue: {cmds:?}"
    );
    assert_eq!(
        changes,
        [
            ModelChange::PaneContinued { pane: PaneId(0) },
            ModelChange::ResyncRequired { pane: PaneId(0) }
        ]
    );
}

#[test]
fn a_resume_behind_an_older_capture_recaptures_after_the_continue() {
    // Shown, hidden and shown again within one round trip: the second
    // continue's batched capture is skipped while the first is pending.
    // That first capture predates the pause, so the continue's reply
    // must recapture.
    let mut client = visibility_client();
    let both = Some(BTreeSet::from([WindowId(0), WindowId(1)]));
    let one = Some(BTreeSet::from([WindowId(0)]));
    for _ in client.set_output_windows(one.clone()) {
        client.handle_event(reply(&[]));
    }
    assert_eq!(client.set_output_windows(both.clone()).len(), 2);
    assert_eq!(
        client.set_output_windows(one),
        ["refresh-client -A '%2:pause'\n"]
    );
    assert_eq!(
        client.set_output_windows(both),
        ["refresh-client -A '%2:continue'\n"],
        "an older capture is still pending"
    );
    assert!(client.handle_event(reply(&[])).is_empty());
    assert!(captured(&mut client, &[b"before the pause"]).is_empty());
    assert!(client.handle_event(reply(&[])).is_empty());
    assert_eq!(
        client.handle_event(reply(&[])),
        [capture_line(2, 200)],
        "the second continue's reply recaptures"
    );
    captured(&mut client, &[b"after the continue"]);
    assert!(client.seed_complete());
    assert_eq!(
        client.model.panes[&PaneId(2)].content.seed,
        [b"after the continue"]
    );

    // The same backup for a user continue after a flow-control pause.
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Pause { pane: PaneId(0) });
    assert_eq!(c.continue_pane(PaneId(0)).len(), 2);
    c.handle_event(Event::Pause { pane: PaneId(0) });
    assert_eq!(
        c.continue_pane(PaneId(0)).len(),
        1,
        "an older capture is still pending"
    );
    c.handle_event(reply(&[]));
    captured(&mut c, &[b"before the second pause"]);
    let recapture = c.handle_event(reply(&[]));
    assert_eq!(recapture, [capture_line(0, 200)]);
    captured(&mut c, &[b"after the continue"]);
    assert!(c.seed_complete());
    assert_eq!(
        c.model().panes[&PaneId(0)].content.seed,
        [b"after the continue"]
    );
}

#[test]
fn pause_continue_for_unknown_pane_is_ignored() {
    let (mut c, _) = seeded_client();
    assert!(c.handle_event(Event::Pause { pane: PaneId(9) }).is_empty());
    assert!(
        c.handle_event(Event::Continue { pane: PaneId(9) })
            .is_empty(),
        "no capture for a pane the model does not know"
    );
    assert!(!c.model().panes.contains_key(&PaneId(9)), "no phantom pane");
    assert!(c.drain_issues().is_empty());
}

#[test]
fn continue_without_prior_pause_still_reseeds() {
    let (mut c, _) = seeded_client();
    let (cmds, changes) = c.handle_event_with_changes(Event::Continue { pane: PaneId(1) });
    assert_eq!(cmds, [capture_line(1, 200)]);
    assert_eq!(
        changes,
        vec![ModelChange::ResyncRequired { pane: PaneId(1) }]
    );
    captured(&mut c, &[b"resynced"]);
    assert!(c.seed_complete());
}

#[test]
fn paused_pane_killed_then_continue_is_ignored() {
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Pause { pane: PaneId(1) });
    // `kill-pane`: %1 gone from the layout.
    let shrunk = checksummed("80x24,0,0,0");
    let recapture = c.handle_event(Event::LayoutChange {
        window: WindowId(0),
        layout: shrunk,
        visible_layout: None,
        flags: None,
    });
    // %0 grew into the space, so it is captured afresh.
    assert_eq!(recapture, [capture_line(0, 200)]);
    captured(&mut c, &[b"grown"]);
    assert!(!c.model().panes.contains_key(&PaneId(1)));
    // A straggling %continue for the dead pane: no phantom, no
    // capture.
    assert!(
        c.handle_event(Event::Continue { pane: PaneId(1) })
            .is_empty()
    );
    assert!(!c.model().panes.contains_key(&PaneId(1)));
    assert!(c.seed_complete());
}

#[test]
fn resume_error_reply_surfaces_and_resyncs_for_its_batched_capture() {
    let (mut c, _) = seeded_client();
    c.handle_event(Event::Pause { pane: PaneId(0) });
    c.continue_pane(PaneId(0));
    let (cmds, changes) = c.handle_event_with_changes(error_reply());
    assert!(
        cmds.is_empty(),
        "failed resume asks for nothing more: {cmds:?}"
    );
    // Its batched capture still replaces the baseline: subscribers resync.
    assert_eq!(changes, [ModelChange::ResyncRequired { pane: PaneId(0) }]);
    assert!(
        c.model().panes[&PaneId(0)].paused,
        "failed resume leaves the pane paused"
    );
    assert!(!c.seed_complete());
    captured(&mut c, &[b"still paused"]);
    assert!(c.seed_complete(), "nothing left in flight");
    assert_eq!(c.model().panes[&PaneId(0)].content.seed, [b"still paused"]);
    assert_eq!(
        c.drain_issues(),
        vec![Issue::CommandFailed {
            command: "refresh-client -A"
        }]
    );
}

#[test]
fn flow_control_error_reply_surfaces_and_client_survives() {
    let (mut c, _) = seeded_client();
    let sent = c.enable_flow_control(1);
    assert_eq!(sent, vec!["refresh-client -f pause-after=1\n".to_string()]);
    c.handle_event(error_reply());
    assert_eq!(
        c.drain_issues(),
        vec![Issue::CommandFailed {
            command: "refresh-client -f"
        }]
    );
    // Still fully functional afterwards.
    c.handle_event(Event::Output {
        pane: PaneId(0),
        data: b" ok".to_vec(),
    });
    assert_eq!(c.model().panes[&PaneId(0)].content.deltas, b" ok");
    assert!(c.seed_complete());
}

#[test]
fn refresh_paused_pane_captures_without_continuing_or_resyncing() {
    let (mut c, _) = seeded_client();
    // An unpaused pane needs no paused refresh.
    assert!(c.refresh_paused_pane(PaneId(0)).is_empty());

    c.handle_event(Event::Pause { pane: PaneId(0) });
    assert!(c.model().panes[&PaneId(0)].paused);

    let cmds = c.refresh_paused_pane(PaneId(0));
    assert_eq!(cmds, [capture_line(0, 200)]);
    assert!(!c.seed_complete());
    assert!(
        cmds.iter().all(|cmd| !cmd.contains(":continue")),
        "paused refresh never resumes live output: {cmds:?}"
    );
    // Calling again while capture is already pending does not double-capture.
    assert!(c.refresh_paused_pane(PaneId(0)).is_empty());

    let (follow, changes) =
        c.handle_event_with_changes(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t"]));
    assert!(follow.is_empty() && changes.is_empty());
    let (follow, changes) = c.handle_event_with_changes(reply(&[b"throttled frame"]));
    assert!(follow.is_empty());
    assert!(
        changes.is_empty(),
        "paused refresh never emits ResyncRequired: {changes:?}"
    );
    assert!(c.seed_complete());
    assert!(
        c.model().panes[&PaneId(0)].paused,
        "pane stays paused after refresh"
    );
    assert_eq!(
        c.model().panes[&PaneId(0)].content.seed,
        [b"throttled frame"]
    );

    // Hidden panes are not refreshed while output is suspended.
    c.set_output_windows(Some(BTreeSet::new()));
    assert!(c.refresh_paused_pane(PaneId(0)).is_empty());
}
