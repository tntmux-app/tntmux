use super::fixtures_tests::{
    capture_line, captured, checksummed, error_reply, reply, two_pane_client,
};
use super::{Issue, SessionClient};
use crate::control::frame::{Event, PaneId, Reply, WindowId};
use crate::control::layout::parse_layout;
use crate::failure::{ControlFailure, InvalidArgument, Rejection};

#[test]
fn pane_swap_validates_target_and_waits_for_authoritative_geometry() {
    let mut client = two_pane_client();
    let token = client.model.windows[&WindowId(2)].layout_token();
    for (window, expected, source, destination) in [
        (99, token.as_str(), 7, 8),
        (2, "stale", 7, 8),
        (2, token.as_str(), 7, 7),
        (2, token.as_str(), 99, 8),
        (2, token.as_str(), 7, 99),
    ] {
        assert!(
            client
                .swap_panes(
                    1,
                    WindowId(window),
                    expected,
                    PaneId(source),
                    PaneId(destination)
                )
                .is_err()
        );
    }
    client.model.panes.get_mut(&PaneId(8)).unwrap().window = WindowId(3);
    assert!(
        client
            .swap_panes(1, WindowId(2), &token, PaneId(7), PaneId(8))
            .is_err()
    );
    client.model.panes.get_mut(&PaneId(8)).unwrap().window = WindowId(2);
    assert_eq!(
        client
            .swap_panes(42, WindowId(2), &token, PaneId(7), PaneId(8))
            .unwrap(),
        ["swap-pane -d -s %7 -t %8\n"]
    );
    assert!(client.drain_window_replies().is_empty());
    assert_eq!(client.handle_event(reply(&[])).len(), 1);
    assert!(client.drain_window_replies().is_empty());
    let layout = checksummed("80x24,0,0{39x24,0,0,8,40x24,40,0,7}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(client.drain_window_replies()[0].result, Ok((80, 24)));
    assert_eq!(client.model.pane_geom(PaneId(7)).unwrap().x, 40);
    assert_eq!(client.model.pane_geom(PaneId(8)).unwrap().w, 39);
}

#[test]
fn pane_swap_rejects_zoom_missing_layout_and_absent_layout_leaf() {
    let mut client = two_pane_client();
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.visible_layout = Some(parse_layout(&checksummed("80x24,0,0,7")).unwrap());
    let token = window.layout_token();
    assert!(
        client
            .swap_panes(1, WindowId(2), &token, PaneId(7), PaneId(8))
            .is_err()
    );
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.layout = window.visible_layout.clone();
    let token = window.layout_token();
    assert!(
        client
            .swap_panes(1, WindowId(2), &token, PaneId(7), PaneId(8))
            .is_err()
    );
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.layout = None;
    let token = window.layout_token();
    assert!(
        client
            .swap_panes(1, WindowId(2), &token, PaneId(7), PaneId(8))
            .is_err()
    );
}

#[test]
fn pane_split_and_zoom_validate_their_pane_and_wait_for_authoritative_geometry() {
    let mut client = two_pane_client();
    let token = client.model.windows[&WindowId(2)].layout_token();
    for (window, expected, pane) in [
        (99, token.as_str(), 7),
        (2, "stale", 7),
        (2, token.as_str(), 99),
    ] {
        assert!(
            client
                .split_pane(1, WindowId(window), expected, PaneId(pane), true)
                .is_err()
        );
        assert!(
            client
                .zoom_pane(1, WindowId(window), expected, PaneId(pane))
                .is_err()
        );
    }
    client.model.panes.get_mut(&PaneId(8)).unwrap().window = WindowId(3);
    assert!(
        client
            .split_pane(1, WindowId(2), &token, PaneId(8), false)
            .is_err()
    );
    assert!(client.zoom_pane(1, WindowId(2), &token, PaneId(8)).is_err());
    client.model.panes.get_mut(&PaneId(8)).unwrap().window = WindowId(2);
    // Side by side (tmux's %) or stacked ("), the new pane left inactive.
    assert_eq!(
        client
            .split_pane(41, WindowId(2), &token, PaneId(8), true)
            .unwrap(),
        ["split-window -d -h -t %8\n"]
    );
    assert_eq!(client.handle_event(reply(&[])).len(), 1);
    assert!(client.drain_window_replies().is_empty());
    // (Confirmed by the window's geometry alone: this reply leaves the panes as they were.)
    let layout = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    let replies = client.drain_window_replies();
    assert_eq!(replies[0].request, 41);
    assert_eq!(replies[0].result, Ok((80, 24)));
    let token = client.model.windows[&WindowId(2)].layout_token();
    assert_eq!(
        client
            .split_pane(42, WindowId(2), &token, PaneId(7), false)
            .unwrap(),
        ["split-window -d -t %7\n"]
    );
    client.handle_event(reply(&[]));
    client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(client.drain_window_replies()[0].request, 42);
    // Zoom toggles: the window's visible layout becomes the one pane, and back.
    assert_eq!(
        client
            .zoom_pane(43, WindowId(2), &token, PaneId(7))
            .unwrap(),
        ["resize-pane -Z -t %7\n"]
    );
    client.handle_event(reply(&[]));
    let zoomed = checksummed("80x24,0,0,7");
    let row = format!("@2\t2\t1\t{layout}\t{zoomed}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    let replies = client.drain_window_replies();
    assert_eq!(
        (replies[0].request, replies[0].result.clone()),
        (43, Ok((80, 24)))
    );
    assert_ne!(
        client.model.windows[&WindowId(2)].visible_layout,
        client.model.windows[&WindowId(2)].layout
    );
}

#[test]
fn a_hooks_replies_between_a_split_and_its_refresh_answer_nothing_of_ours() {
    let mut client = two_pane_client();
    let token = client.model.windows[&WindowId(2)].layout_token();
    client
        .split_pane(41, WindowId(2), &token, PaneId(7), true)
        .unwrap();
    assert_eq!(client.handle_event(reply(&[])).len(), 1);
    // after-split-window's own command (a select-layout, say) replies, flagged 0, before the refresh's reply.
    for error in [false, true] {
        client.handle_event(Event::Reply(Reply {
            time: 1,
            num: 0,
            flags: 0,
            body: Vec::new(),
            error,
        }));
    }
    assert!(client.drain_window_replies().is_empty());
    assert!(client.model.windows.contains_key(&WindowId(2)));
    let layout = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(client.drain_window_replies()[0].result, Ok((80, 24)));
    assert!(client.drain_issues().is_empty());
}

#[test]
fn pane_split_and_zoom_need_a_window_layout_holding_their_pane() {
    let mut client = two_pane_client();
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.layout = Some(parse_layout(&checksummed("80x24,0,0,7")).unwrap());
    let token = window.layout_token();
    assert!(
        client
            .split_pane(1, WindowId(2), &token, PaneId(8), true)
            .is_err()
    );
    assert!(client.zoom_pane(1, WindowId(2), &token, PaneId(8)).is_err());
    assert!(client.zoom_pane(1, WindowId(2), &token, PaneId(7)).is_ok());
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.layout = None;
    let token = window.layout_token();
    assert_eq!(
        client.split_pane(1, WindowId(2), &token, PaneId(7), true),
        Err(ControlFailure::Rejected(Rejection::LayoutUnavailable))
    );
}

#[test]
fn renames_and_kills_take_names_literally_and_refresh_once_taken() {
    let mut client = two_pane_client();
    // Names reach tmux as one literal argument, never an option: quoted for its parser, formats escaped.
    assert_eq!(
        client
            .rename_window(1, WindowId(2), "it's #S $HOME ~")
            .unwrap(),
        ["rename-window -t @2 -- 'it'\\''s ##S $HOME ~'\n"]
    );
    assert_eq!(
        client.rename_session(2, "-wip").unwrap(),
        ["rename-session -t $0 -- '-wip'\n"]
    );
    assert_eq!(
        client.kill_window(3, WindowId(2)).unwrap(),
        ["kill-window -t @2\n"]
    );
    assert_eq!(
        client.kill_pane(4, PaneId(8)).unwrap(),
        ["kill-pane -t %8\n"]
    );
    assert_eq!(client.kill_session(5).unwrap(), ["kill-session -t $0\n"]);
    // A reply answers its command; a taken one re-lists the structure, except a killed session's.
    let refresh = client.handle_event(reply(&[]));
    assert!(refresh[0].starts_with("list-windows -F"), "{refresh:?}");
    assert!(refresh[1].starts_with("list-panes -s -F"), "{refresh:?}");
    assert!(client.handle_event(error_reply()).is_empty());
    let _ = client.handle_event(reply(&[]));
    let _ = client.handle_event(reply(&[]));
    assert!(
        client.handle_event(reply(&[])).is_empty(),
        "kill-session refreshes nothing"
    );
    assert_eq!(client.drain_issues(), vec![Issue::CommandRejected]);
    let replies = client.drain_session_replies();
    assert_eq!(
        replies
            .iter()
            .map(|reply| (reply.request, reply.result.clone()))
            .collect::<Vec<_>>(),
        [
            (1, Ok(())),
            (
                2,
                Err(ControlFailure::Rejected(Rejection::Command(Vec::new())))
            ),
            (3, Ok(())),
            (4, Ok(())),
            (5, Ok(()))
        ]
    );
    // The killed window left at once, ahead of its notification.
    assert!(!client.model().windows.contains_key(&WindowId(2)));
    // Nothing reaches tmux for a window or pane it no longer lists, or a name tmux would change.
    assert!(client.rename_window(6, WindowId(9), "x").is_err());
    assert!(client.kill_window(6, WindowId(9)).is_err());
    assert!(client.kill_pane(6, PaneId(99)).is_err());
    let mut fresh = two_pane_client();
    for name in [" lead", "trail ", "a\nb", "end;"] {
        assert!(
            fresh.rename_window(6, WindowId(2), name).is_err(),
            "{name:?}"
        );
    }
    for name in ["", "a:b", "a.b"] {
        assert!(fresh.rename_session(6, name).is_err(), "{name:?}");
    }
    assert_eq!(
        fresh.rename_window(6, WindowId(2), "end;"),
        Err(ControlFailure::InvalidArgument(InvalidArgument::Name))
    );
    assert!(fresh.rename_window(6, WindowId(2), "").is_ok());
    // A `kill-pane` leaves its window to tmux's notification, even with one pane known: a split
    // may be on its way.
    let mut single = two_pane_client();
    single.model.panes.retain(|pane, _| *pane == PaneId(7));
    assert_eq!(
        single.kill_pane(1, PaneId(7)).unwrap(),
        ["kill-pane -t %7\n"]
    );
    let _ = single.handle_event(reply(&[]));
    assert!(single.model().windows.contains_key(&WindowId(2)));
    let mut unseeded = SessionClient::new(200);
    assert!(unseeded.rename_session(1, "x").is_err());
    assert!(unseeded.kill_session(1).is_err());
}

#[test]
fn divider_resize_checks_options_then_acknowledges_and_refreshes() {
    let mut client = two_pane_client();
    let token = client.model.windows[&WindowId(2)].layout_token();
    assert_eq!(
        client
            .resize_divider(91, WindowId(2), &token, 0, 4)
            .unwrap(),
        ["display-message -p -t @2 '#{pane-scrollbars}'\n"]
    );
    assert_eq!(
        client.handle_event(reply(&[b"off"])),
        ["resize-pane -t %7 -R 4\n"]
    );
    assert!(client.drain_window_replies().is_empty());
    assert_eq!(client.handle_event(reply(&[])).len(), 1);
    let layout = checksummed("80x24,0,0{43x24,0,0,7,36x24,44,0,8}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(client.drain_window_replies()[0].result, Ok((80, 24)));
    assert_eq!(client.model.pane_geom(PaneId(7)).unwrap().w, 43);
}

#[test]
fn divider_rejects_stale_zero_unknown_zoomed_and_unsupported_requests() {
    let mut client = two_pane_client();
    let token = client.model.windows[&WindowId(2)].layout_token();
    for (window, expected, id, cells) in [
        (2, "stale", 0, 1),
        (99, token.as_str(), 0, 1),
        (2, token.as_str(), 99, 1),
        (2, token.as_str(), 0, 0),
        (2, token.as_str(), 0, i32::MIN),
    ] {
        assert!(
            client
                .resize_divider(1, WindowId(window), expected, id, cells)
                .is_err()
        );
    }
    assert!(client.seed_complete());
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.visible_layout = Some(parse_layout(&checksummed("80x24,0,0,7")).unwrap());
    let token = window.layout_token();
    assert!(window.dividers().is_empty());
    assert!(client.resize_divider(1, WindowId(2), &token, 0, 1).is_err());
}

#[test]
fn divider_guard_rechecks_layout_and_rejects_scrollbars_or_failed_query() {
    for case in 0..4 {
        let mut client = two_pane_client();
        let token = client.model.windows[&WindowId(2)].layout_token();
        client
            .resize_divider(1, WindowId(2), &token, 0, -1)
            .unwrap();
        let response = match case {
            0 => reply(&[b"on"]),
            1 => error_reply(),
            2 => reply(&[]),
            _ => {
                client.model.windows.get_mut(&WindowId(2)).unwrap().layout = None;
                reply(&[b""])
            }
        };
        assert!(client.handle_event(response).is_empty());
        assert!(client.drain_window_replies()[0].result.is_err());
    }
}

#[test]
fn divider_positive_motion_cannot_fall_back_and_move_the_previous_boundary() {
    let mut client = two_pane_client();
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    let layout = parse_layout(&checksummed(
        "80x24,0,0{38x24,0,0,7,39x24,39,0,8,1x24,79,0,9}",
    ))
    .unwrap();
    window.layout = Some(layout.clone());
    window.visible_layout = Some(layout);
    let token = window.layout_token();
    assert!(client.resize_divider(1, WindowId(2), &token, 1, 1).is_err());
    assert_eq!(
        client
            .checked_divider_command(WindowId(2), &token, 0, 100)
            .unwrap(),
        "resize-pane -t %7 -R 38"
    );
    assert_eq!(
        client
            .checked_divider_command(WindowId(2), &token, 1, -3)
            .unwrap(),
        "resize-pane -t %8 -L 3"
    );
}

#[test]
fn nested_dividers_have_correct_axes_targets_and_conservative_capacity() {
    let perpendicular = parse_layout(&checksummed(
        "80x24,0,0{39x24,0,0,7,40x24,40,0[40x10,40,0,8,40x13,40,11,9]}",
    ))
    .unwrap();
    assert_eq!(perpendicular.dividers()[0].forward_capacity, 39);
    let same_axis = parse_layout(&checksummed(
        "80x24,0,0{39x24,0,0,7,40x24,40,0{20x24,40,0,8,19x24,61,0,9}}",
    ))
    .unwrap();
    assert_eq!(same_axis.dividers()[0].forward_capacity, 37);
    let custom = parse_layout(&checksummed(
        "80x24,0,0{39x24,0,0{20x24,0,0,7,18x24,21,0,8},40x24,40,0,9}",
    ))
    .unwrap();
    assert_eq!(custom.dividers()[0].target, None);
    assert_eq!(custom.dividers()[1].target, Some(PaneId(7)));
    let layout = parse_layout(&checksummed(
        "80x24,0,0{39x24,0,0[39x10,0,0,7,39x13,0,11,8],40x24,40,0,9}",
    ))
    .unwrap();
    let dividers = layout.dividers();
    assert_eq!(dividers.len(), 2);
    assert_eq!(
        (
            dividers[0].x,
            dividers[0].y,
            dividers[0].length,
            dividers[0].target,
            dividers[0].forward_capacity
        ),
        (39, 0, 24, Some(PaneId(7)), 39)
    );
    assert!(dividers[0].vertical);
    assert_eq!(
        (
            dividers[1].x,
            dividers[1].y,
            dividers[1].length,
            dividers[1].target,
            dividers[1].forward_capacity
        ),
        (0, 10, 39, Some(PaneId(7)), 11)
    );
    assert!(!dividers[1].vertical);
    let mut client = two_pane_client();
    let window = client.model.windows.get_mut(&WindowId(2)).unwrap();
    window.layout = Some(layout.clone());
    window.visible_layout = Some(layout);
    let token = window.layout_token();
    assert_eq!(
        client
            .checked_divider_command(WindowId(2), &token, 1, 100)
            .unwrap(),
        "resize-pane -t %7 -D 11"
    );
    assert_eq!(
        client
            .checked_divider_command(WindowId(2), &token, 1, -1)
            .unwrap(),
        "resize-pane -t %7 -U 1"
    );
}

#[test]
fn window_resize_requires_command_ack_and_fresh_geometry() {
    let mut client = two_pane_client();
    assert_eq!(
        client.size_window(17, WindowId(2), Some((100, 30))),
        ["resize-window -t @2 -x 100 -y 30\n"]
    );
    assert!(client.drain_window_replies().is_empty());
    let commands = client.handle_event(reply(&[]));
    assert_eq!(commands.len(), 1);
    assert!(commands[0].contains("window_visible_layout"));
    assert!(client.drain_window_replies().is_empty());
    let layout = checksummed("100x30,0,0{49x30,0,0,7,50x30,50,0,8}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let commands = client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(
        commands.len(),
        2,
        "changed pane dimensions must be recaptured"
    );
    let completed = client.drain_window_replies();
    assert_eq!(completed.len(), 1);
    assert_eq!(completed[0].request, 17);
    assert_eq!(completed[0].result, Ok((100, 30)));
    assert_eq!(commands, [capture_line(7, 200), capture_line(8, 200)]);
    assert!(!client.seed_complete());
    captured(&mut client, &[b"new left"]);
    captured(&mut client, &[b"new right"]);
    assert!(client.seed_complete());
    assert_eq!(client.model().panes[&PaneId(7)].content.seed, [b"new left"]);
}

#[test]
fn window_resize_rejects_failed_commands_queries_missing_and_malformed_geometry() {
    for stage in [0, 1, 2, 3] {
        let mut client = two_pane_client();
        client.size_window(3, WindowId(2), Some((100, 30)));
        if stage == 0 {
            assert!(client.handle_event(error_reply()).is_empty());
        } else {
            client.handle_event(reply(&[]));
            match stage {
                1 => {
                    client.handle_event(error_reply());
                }
                2 => {
                    client.handle_event(reply(&[]));
                }
                _ => {
                    client.handle_event(reply(&[b"@2\t2\t1\tbad\tbad\twork"]));
                }
            }
        }
        let completed = client.drain_window_replies();
        assert_eq!(completed.len(), 1);
        assert!(completed[0].result.is_err());
    }
}

#[test]
fn window_size_release_is_window_scoped_and_acknowledged() {
    let mut client = two_pane_client();
    assert_eq!(
        client.size_window(5, WindowId(2), None),
        ["set-window-option -t @2 window-size latest\n"]
    );
    client.handle_event(reply(&[]));
    assert!(client.drain_window_replies().is_empty());
    let layout = checksummed("80x24,0,0{39x24,0,0,7,40x24,40,0,8}");
    let row = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[row.as_bytes()]));
    assert_eq!(client.drain_window_replies()[0].result, Ok((80, 24)));
    assert!(client.seed_complete());
}
