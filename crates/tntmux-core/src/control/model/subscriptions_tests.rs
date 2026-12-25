use super::fixtures_tests::{
    captured, checksummed, error_reply, reply, seeded_client, two_pane_client,
};
use super::rows::{parse_pane_command, parse_pane_command_with_pid, parse_pane_line};
use super::subscriptions::PANE_TITLE_FORMAT;
use super::{
    Issue, ModelChange, PANE_COMMAND_FORMAT, PANE_COMMAND_SUBSCRIPTION, PANE_TITLE_SUBSCRIPTION,
    PaneCommand, PaneMetadata, SessionClient, SubscribeError,
};
use crate::control::frame::{Event, PaneId, WindowId};

#[test]
fn pane_titles_seed_reconnect_and_metadata_preserve_terminal_content() {
    let mut client = SessionClient::new(200);
    let layout = checksummed("80x24,0,0,7");
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    for title in ["shell café \\015 : #{literal}", "after reconnect"] {
        let commands = client.start_seed();
        assert_eq!(commands.len(), 5);
        assert_eq!(
            commands[2],
            format!(
                "list-panes -s -F '#{{pane_id}}\t#{{window_id}}\t{PANE_COMMAND_FORMAT}\t{PANE_TITLE_FORMAT}'\n"
            )
        );
        assert_eq!(
            commands[3],
            format!("refresh-client -B '{PANE_TITLE_SUBSCRIPTION}:%*:{PANE_TITLE_FORMAT}'\n")
        );
        assert_eq!(
            commands[4],
            "refresh-client -B 'tntmux-pcmd:%*:#{?pane_in_mode,1:#{s/.*[^a-z0-9_-].*//;=32:pane_mode},0};#{?pane_pid,#{pane_pid},0} \
             #{?pane_dead,,#{s/.*[^A-Za-z0-9._+-].*//;=32:pane_current_command}}'\n"
        );
        let pane = format!("%7\t@2\t0 bash\t{title}");
        // The two subscriptions' replies, then the capture.
        for body in ["$0\t123\t100\t101\twork", &window, &pane, "", ""] {
            client.handle_event(reply(&[body.as_bytes()]));
        }
        captured(&mut client, &[b"retained content"]);
        assert!(client.seed_complete());
        assert_eq!(client.model().panes[&PaneId(7)].title, title.as_bytes());
        assert_eq!(
            client.model().panes[&PaneId(7)].command,
            parse_pane_command(b"0 bash")
        );
        let content = client.model().panes[&PaneId(7)].content.clone();
        for value in ["build λ \\tab : title", ""] {
            let (commands, changes) =
                client.handle_event_with_changes(Event::SubscriptionChanged {
                    name: PANE_TITLE_SUBSCRIPTION.into(),
                    args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
                    value: value.as_bytes().to_vec(),
                });
            assert!(
                commands.is_empty(),
                "a title update must not issue queries or captures"
            );
            assert_eq!(client.model().panes[&PaneId(7)].title, value.as_bytes());
            assert_eq!(client.model().panes[&PaneId(7)].content, content);
            assert!(client.seed_complete());
            assert_eq!(
                changes,
                vec![ModelChange::PaneMetadata(Some(PaneMetadata::Title {
                    pane: PaneId(7),
                    title: value.as_bytes().to_vec()
                }))]
            );
        }
        let title = client.model().panes[&PaneId(7)].title.clone();
        let (commands, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
            name: PANE_COMMAND_SUBSCRIPTION.into(),
            args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
            value: b"0 codex".to_vec(),
        });
        assert!(
            commands.is_empty(),
            "a program update must not issue queries or captures"
        );
        assert_eq!(
            client.model().panes[&PaneId(7)].command,
            parse_pane_command(b"0 codex")
        );
        assert_eq!(client.model().panes[&PaneId(7)].title, title);
        assert_eq!(
            changes,
            vec![ModelChange::PaneMetadata(Some(PaneMetadata::Command {
                pane: PaneId(7),
                command: PaneCommand {
                    command: "codex".into(),
                    in_mode: false,
                    mode: None,
                }
            }))]
        );
        assert!(client.drain_issues().is_empty());
        client.reset();
    }
}

#[test]
fn pane_program_parser_preserves_mode_and_ignores_malformed_updates() {
    let mut client = two_pane_client();
    let pane = PaneId(7);
    for (value, expected) in [
        (b"0 A-z_9.+".as_slice(), Some(("A-z_9.+", false, None))),
        (b"1 ", Some(("", true, None))),
        (b"1:copy-mode agy", Some(("agy", true, Some("copy-mode")))),
        (b"1:view-mode ", Some(("", true, Some("view-mode")))),
        (b"1: agy", Some(("agy", true, None))),
        (b"1:BAD! agy", Some(("agy", true, None))),
        (
            b"1:123456789012345678901234567890123 agy",
            Some(("agy", true, None)),
        ),
        (b"1:copy-mode bad;name", Some(("", true, Some("copy-mode")))),
        (b"1 bad;name", Some(("", true, None))),
        (b"1 \xff", Some(("", true, None))),
        (
            b"0 123456789012345678901234567890123",
            Some(("", false, None)),
        ),
        (b"", None),
        (b"2 vim", None),
        (b"0:copy-mode vim", None),
        (b"0vim", None),
        (b"0", None),
    ] {
        let mut row = b"%7\t@2\t".to_vec();
        row.extend(value);
        row.extend(b"\ttitle");
        let command = expected.map(|(command, in_mode, mode)| PaneCommand {
            command: command.into(),
            in_mode,
            mode: mode.map(str::to_owned),
        });
        assert_eq!(
            parse_pane_line(&row),
            Some((pane, WindowId(2), command.clone(), None, b"title".to_vec()))
        );
        let prior = client.model().panes[&pane].command.clone();
        let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
            name: PANE_COMMAND_SUBSCRIPTION.into(),
            args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
            value: value.to_vec(),
        });
        assert!(writes.is_empty());
        assert_eq!(
            changes,
            [match &command {
                Some(command) => ModelChange::PaneMetadata(Some(PaneMetadata::Command {
                    pane,
                    command: command.clone(),
                })),
                None => ModelChange::PaneMetadata(None),
            }]
        );
        assert_eq!(client.model().panes[&pane].command, command.or(prior));
    }
}

#[test]
fn pane_titles_reject_missing_metadata_and_never_invent_removed_panes() {
    assert_eq!(
        parse_pane_line(b"%2\t@3\t\t"),
        Some((PaneId(2), WindowId(3), None, None, Vec::new()))
    );
    assert_eq!(
        parse_pane_line(b"%2\t@3\t0;42 vim\tone\ttwo"),
        Some((
            PaneId(2),
            WindowId(3),
            parse_pane_command(b"0 vim"),
            Some(42),
            b"one\ttwo".to_vec()
        ))
    );
    for line in [
        b"%2\t@3".as_slice(),
        b"%2\t@3\t0 vim",
        b"@2\t2\t@3\tname",
        b"%2\t%3\t0 vim\tname",
    ] {
        assert!(parse_pane_line(line).is_none());
    }
    let (mut client, _) = seeded_client();
    for name in [PANE_TITLE_SUBSCRIPTION, PANE_COMMAND_SUBSCRIPTION] {
        for target in ["%999", "malformed"] {
            client.handle_event(Event::SubscriptionChanged {
                name: name.into(),
                args: vec![target.into()],
                value: b"stale".to_vec(),
            });
        }
    }
    assert_eq!(client.model().panes.len(), 2);
    assert!(
        client
            .model()
            .panes
            .values()
            .all(|pane| pane.title.is_empty() && pane.command.is_none())
    );
    assert_eq!(
        client.drain_issues(),
        vec![
            Issue::BadFormatLine {
                line: b"malformed".to_vec()
            };
            2
        ]
    );
}

#[test]
fn unrelated_subscriptions_leave_the_model_unchanged() {
    let (mut client, _) = seeded_client();
    let before = client.model().clone();
    for args in [vec!["$0", "@0", "0", "%0"], vec!["$0"]] {
        let (commands, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
            name: "someone-elses".into(),
            args: args.into_iter().map(String::from).collect(),
            value: b"value".to_vec(),
        });
        assert!(commands.is_empty());
        assert_eq!(changes, vec![ModelChange::PaneMetadata(None)]);
    }
    assert_eq!(client.model(), &before);
    assert!(client.drain_issues().is_empty());
}

#[test]
fn subscribe_rejects_arguments_tmux_would_misparse() {
    let mut c = SessionClient::new(200);
    let cases = [
        ("", Some("@*"), "#{f}", SubscribeError::BadName),
        ("a:b", Some("@*"), "#{f}", SubscribeError::BadName),
        ("a b", Some("@*"), "#{f}", SubscribeError::BadName),
        ("a'b", Some("@*"), "#{f}", SubscribeError::BadName),
        ("ok", Some("@ *"), "#{f}", SubscribeError::BadTarget),
        ("ok", Some("x:y"), "#{f}", SubscribeError::BadTarget),
        ("ok", Some("@*"), "", SubscribeError::BadFormat),
        ("ok", Some("@*"), "#{f}'", SubscribeError::BadFormat),
        ("ok", Some("@*"), "#{f}\n", SubscribeError::BadFormat),
    ];
    for (name, target, format, want) in cases {
        assert_eq!(
            c.subscribe(name, target, format),
            Err(want),
            "subscribe({name:?}, {target:?}, {format:?})"
        );
    }
    assert_eq!(c.unsubscribe("a b"), Err(SubscribeError::BadName));
    // Nothing invalid left a tag in flight.
    assert!(c.handle_event(reply(&[])).is_empty());
    assert_eq!(c.drain_issues(), vec![Issue::OrphanReply]);

    // The valid forms produce the documented command lines.
    let sub = c.subscribe("ok", None, "#{session_name}").unwrap();
    assert_eq!(
        sub,
        vec!["refresh-client -B 'ok::#{session_name}'\n".to_string()]
    );
    let unsub = c.unsubscribe("ok").unwrap();
    assert_eq!(unsub, vec!["refresh-client -B ok\n".to_string()]);
}

#[test]
fn exit_pane_mode_cancels_mode_and_refreshes_pane_command_in_one_round_trip() {
    let mut client = two_pane_client();
    let pane = PaneId(7);
    assert!(client.exit_pane_mode(PaneId(999)).is_empty());

    // Enter copy-mode via subscription first.
    client.handle_event(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"1:copy-mode agy".to_vec(),
    });
    assert_eq!(
        client.model().panes[&pane].command,
        Some(PaneCommand {
            command: "agy".into(),
            in_mode: true,
            mode: Some("copy-mode".into()),
        })
    );

    let commands = client.exit_pane_mode(pane);
    assert_eq!(
        commands,
        vec![
            "copy-mode -q -t %7\n".to_string(),
            format!("display-message -p -t %7 '{PANE_COMMAND_FORMAT}'\n"),
        ]
    );
    // Reply to copy-mode -q: no body, no issues.
    let (writes, changes) = client.handle_event_with_changes(reply(&[]));
    assert!(writes.is_empty());
    assert!(changes.is_empty());
    // Reply to display-message: updates model and emits PaneMetadata::Command immediately.
    let (writes, changes) = client.handle_event_with_changes(reply(&[b"0 agy"]));
    assert!(writes.is_empty());
    let expected = PaneCommand {
        command: "agy".into(),
        in_mode: false,
        mode: None,
    };
    assert_eq!(client.model().panes[&pane].command, Some(expected.clone()));
    assert_eq!(
        changes,
        vec![ModelChange::PaneMetadata(Some(PaneMetadata::Command {
            pane,
            command: expected,
        }))]
    );
    assert!(client.drain_issues().is_empty());

    // If a racing subscription already delivered the same command, the reply emits nothing extra.
    let _ = client.exit_pane_mode(pane);
    let _ = client.handle_event_with_changes(reply(&[]));
    let (_, changes) = client.handle_event_with_changes(reply(&[b"0 agy"]));
    assert!(changes.is_empty());

    // Errors on a vanished pane record issues without failing output visibility.
    let _ = client.exit_pane_mode(pane);
    client.handle_event(error_reply());
    client.handle_event(error_reply());
    assert!(client.output_error().is_none());
    assert_eq!(
        client.drain_issues(),
        vec![
            Issue::CommandFailed {
                command: "copy-mode -q",
            },
            Issue::CommandFailed {
                command: "display-message (pane program)",
            },
        ]
    );

    // Malformed display-message body records BadFormatLine.
    let _ = client.exit_pane_mode(pane);
    client.handle_event(reply(&[]));
    client.handle_event(reply(&[b"not-a-mode"]));
    assert_eq!(
        client.drain_issues(),
        vec![Issue::BadFormatLine {
            line: b"not-a-mode".to_vec(),
        }]
    );
}

#[test]
fn pane_pid_change_reseeds_visible_pane_and_handles_in_flight_captures_and_hidden_panes() {
    assert_eq!(
        parse_pane_command_with_pid(b"1:copy-mode;4321 less"),
        Some((
            PaneCommand {
                command: "less".into(),
                in_mode: true,
                mode: Some("copy-mode".into()),
            },
            Some(4321),
        ))
    );
    assert_eq!(
        parse_pane_command_with_pid(b"0; bash"),
        Some((
            PaneCommand {
                command: "bash".into(),
                in_mode: false,
                mode: None,
            },
            None,
        ))
    );
    assert_eq!(
        parse_pane_command_with_pid(b"0;0 "),
        Some((
            PaneCommand {
                command: String::new(),
                in_mode: false,
                mode: None,
            },
            None,
        ))
    );
    for bad in [b"0;abc bash".as_slice(), b"2;42 bash"] {
        assert_eq!(parse_pane_command_with_pid(bad), None, "{bad:?}");
    }

    let mut client = SessionClient::new(200);
    let _ = client.start_seed();
    let layout = checksummed("80x24,0,0,7");
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    client.handle_event(reply(&[b"$0\t123\t100\t101\twork"]));
    client.handle_event(reply(&[window.as_bytes()]));
    client.handle_event(reply(&[b"%7\t@2\t0;100 vim\told title"]));
    for _ in 0..2 {
        client.handle_event(reply(&[]));
    }
    client.handle_event(reply(&[b"0\t1\t0\t1\t0\t3\t4\t0\t1\t1\t1\tbar\t0"]));
    client.handle_event(reply(&[b"old screen"]));
    assert!(client.seed_complete());
    assert_eq!(client.model().panes[&PaneId(7)].pid, Some(100));
    assert_eq!(client.model().panes[&PaneId(7)].bracketed_paste, Some(true));
    assert_eq!(
        client.model().panes[&PaneId(7)]
            .cursor
            .and_then(|c| c.style),
        Some(super::CursorStyle::SteadyBar)
    );

    // Empty pid (for example, a dead pane) preserves the last known pid without spuriously reseeding.
    let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0; ".to_vec(),
    });
    assert!(writes.is_empty());
    assert_eq!(client.model().panes[&PaneId(7)].pid, Some(100));
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );

    // Dead-pane pid 0 (tmux 3.8 remain-on-exit fallback) preserves the last known pid without
    // spuriously reseeding on exit.
    let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;0 ".to_vec(),
    });
    assert!(writes.is_empty());
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );
    assert_eq!(client.model().panes[&PaneId(7)].pid, Some(100));

    // Respawn changes pid 100 -> 200: drops stale content/modes and issues a fresh capture;
    // ResyncRequired waits until that capture lands so same-tick metadata updates aren't dropped.
    let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;200 bash".to_vec(),
    });
    assert_eq!(writes.len(), 1);
    assert!(writes[0].contains("capture-pane"));
    assert!(!client.seed_complete());
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. })),
        "ResyncRequired waits for the post-respawn capture to complete"
    );
    assert!(client.model().panes[&PaneId(7)].content.seed.is_empty());
    assert_eq!(client.model().panes[&PaneId(7)].mouse_mode, None);
    assert_eq!(client.model().panes[&PaneId(7)].bracketed_paste, None);

    // A second respawn while the first post-respawn capture is still in flight sets recapture_again,
    // discards the stale capture reply, immediately triggers another fresh capture, and emits
    // ResyncRequired once the final capture completes.
    let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;300 zsh".to_vec(),
    });
    assert!(
        writes.is_empty(),
        "must wait for in-flight capture before recapturing"
    );
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );
    assert!(
        client
            .handle_event(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t1\t\t"]))
            .is_empty()
    );
    let (follow_up, changes) = client.handle_event_with_changes(reply(&[b"stale pid 200"]));
    assert_eq!(follow_up.len(), 1);
    assert!(follow_up[0].contains("capture-pane"));
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );
    assert!(!client.seed_complete());
    client.handle_event(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t0\tblock\t0"]));
    let (_, changes) = client.handle_event_with_changes(reply(&[b"fresh pid 300"]));
    assert!(
        changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { pane } if *pane == PaneId(7)))
    );
    assert!(client.seed_complete());
    assert_eq!(
        client.model().panes[&PaneId(7)].content.seed,
        [b"fresh pid 300".to_vec()]
    );
    assert_eq!(
        client.model().panes[&PaneId(7)].bracketed_paste,
        Some(false)
    );
    assert_eq!(
        client.model().panes[&PaneId(7)]
            .cursor
            .and_then(|c| c.style),
        Some(super::CursorStyle::SteadyBlock)
    );

    // Tag::PaneCommand (exit_pane_mode) also detects pid changes.
    let _ = client.exit_pane_mode(PaneId(7));
    client.handle_event(reply(&[]));
    let (writes, changes) = client.handle_event_with_changes(reply(&[b"0;400 fish"]));
    assert_eq!(writes.len(), 1);
    assert!(writes[0].contains("capture-pane"));
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );
    client.handle_event(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t"]));
    let (_, changes) = client.handle_event_with_changes(reply(&[b"fresh pid 400"]));
    assert!(
        changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { pane } if *pane == PaneId(7)))
    );
    assert!(client.seed_complete());
    assert_eq!(client.model().panes[&PaneId(7)].bracketed_paste, None);

    // Respawn on a hidden pane clears stale state without issuing a capture or ResyncRequired.
    let _ = client.set_output_windows(Some(std::collections::BTreeSet::new()));
    let (writes, changes) = client.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;500 sh".to_vec(),
    });
    assert!(writes.is_empty());
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );
    assert!(client.model().panes[&PaneId(7)].content.seed.is_empty());
    assert_eq!(client.model().panes[&PaneId(7)].pid, Some(500));

    // list-panes refresh detects pid changes (including live -> empty pane pid 0), and errors
    // or pane removal while recapture_again is pending clear recapture_again cleanly.
    let mut client2 = SessionClient::new(200);
    let _ = client2.start_seed();
    client2.handle_event(reply(&[b"$0\t123\t100\t101\twork"]));
    client2.handle_event(reply(&[window.as_bytes()]));
    client2.handle_event(reply(&[b"%7\t@2\t0;100 vim\ttitle"]));
    for _ in 0..2 {
        client2.handle_event(reply(&[]));
    }
    client2.handle_event(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t1\t\t"]));
    client2.handle_event(reply(&[b"initial"]));
    assert!(client2.seed_complete());

    // Structure refresh reporting a changed positive pid triggers respawn reseed.
    let _ = client2.handle_event(Event::WindowAdd {
        window: WindowId(3),
    });
    client2.handle_event(reply(&[window.as_bytes()]));
    let (writes, changes) =
        client2.handle_event_with_changes(reply(&[b"%7\t@2\t0;250 sh\trespawned"]));
    assert_eq!(writes.len(), 1);
    assert!(writes[0].contains("capture-pane"));
    assert!(
        !changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { .. }))
    );

    // Respawn while capture is pending, followed by InputModes %error, clears recapture_again
    // and emits ResyncRequired so visible subscribers resync.
    let (writes, _) = client2.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;600 bash".to_vec(),
    });
    assert!(writes.is_empty());
    let (writes, changes) = client2.handle_event_with_changes(error_reply());
    assert!(writes.is_empty());
    assert!(
        changes
            .iter()
            .any(|c| matches!(c, ModelChange::ResyncRequired { pane } if *pane == PaneId(7)))
    );
    assert!(client2.drain_issues().len() == 1);

    // Respawn while capture is pending, followed by window close and stale capture reply, stays clean.
    let mut out = Vec::new();
    client2.push_capture(&mut out, PaneId(7));
    assert_eq!(out.len(), 1);
    let _ = client2.handle_event_with_changes(Event::SubscriptionChanged {
        name: PANE_COMMAND_SUBSCRIPTION.into(),
        args: vec!["$0".into(), "@2".into(), "0".into(), "%7".into()],
        value: b"0;700 zsh".to_vec(),
    });
    client2.handle_event(Event::WindowClose {
        window: WindowId(2),
    });
    assert!(
        client2
            .handle_event(reply(&[b"0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t0\t\t"]))
            .is_empty()
    );
    assert!(client2.handle_event(reply(&[b"vanished"])).is_empty());
    assert!(client2.seed_complete());
}
