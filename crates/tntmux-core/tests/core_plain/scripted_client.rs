//! Client contracts on the public transport port with a scripted tmux peer.

use std::sync::Arc;
use std::time::Duration;

use tntmux_core::client::{
    CloseReason, CoreClient, CoreError, Delivery, EventReceiver, SessionEvent, SessionLease,
    StructureChange,
};
use tntmux_core::control::frame::{PaneId, WindowId};
use tntmux_core::control::model::{PaneCommand, PaneMetadata};
use tntmux_core::failure::{ProtocolFailure, Rejection, RemoteFailure, RetryClass};
use tntmux_core::ops::SessionIdentity;
use tntmux_core::transport::{ExecOutput, Host, TransportError};
use tntmux_testkit::tmux::{
    NORMAL_MODES, answer, answer_prefix, args, attach, capture, detach, host, listing, seed,
    version, window_row,
};
use tntmux_testkit::{Call, Connect, ScriptedTransport, Step, gate};
use tokio::time::timeout;

const QUICK: Duration = Duration::from_secs(1);
const IDENTITY: SessionIdentity = SessionIdentity {
    server_pid: 123,
    server_started: 100,
    session_created: 101,
};

fn client(attempts: Vec<Connect>) -> (CoreClient, Arc<ScriptedTransport>) {
    let transport = ScriptedTransport::new(attempts);
    let core = CoreClient::new(transport.clone());
    (core, transport)
}

fn connect_raw(host: &Host, calls: Vec<Call>) -> Connect {
    Connect {
        host: host.clone(),
        result: Ok(calls),
    }
}

fn connect(host: &Host, mut calls: Vec<Call>) -> Connect {
    calls.insert(0, version("tmux 3.6"));
    connect_raw(host, calls)
}

async fn open(
    core: &CoreClient,
    host: &Host,
    socket: Option<&str>,
) -> Result<(SessionLease, EventReceiver), CoreError> {
    timeout(
        QUICK,
        core.open_session(
            host.clone(),
            "work",
            socket.map(str::to_string),
            Some(IDENTITY),
        ),
    )
    .await
    .expect("scripted attach did not finish")
}

async fn next_event(events: &mut EventReceiver) -> SessionEvent {
    let Delivery::Event(event, _) = timeout(QUICK, events.recv()).await.unwrap() else {
        panic!("expected a session event");
    };
    event.event.clone()
}

async fn closed(events: &mut EventReceiver, reason: CloseReason) {
    timeout(QUICK, async {
        loop {
            if let Delivery::Closed(actual) = events.recv().await {
                assert_eq!(actual, reason);
                break;
            }
        }
    })
    .await
    .expect("session did not close");
}

#[tokio::test(start_paused = true)]
async fn checked_attach_rejects_a_replaced_seed_and_shares_the_validated_actor() {
    let host = host("fake");
    let mut replaced = seed(124, "stale");
    replaced.push(Step::Eof);
    let mut valid = seed(123, "current");
    detach(&mut valid);
    let socket = Some("work-socket");
    let (core, script) = client(vec![connect(
        &host,
        vec![
            listing(socket, 124),
            listing(socket, 123),
            attach(socket, replaced, None),
            listing(socket, 123),
            attach(socket, valid, Some(0)),
            listing(socket, 123),
        ],
    )]);

    for _ in 0..2 {
        assert!(matches!(
            open(&core, &host, socket).await,
            Err(CoreError::TargetChanged)
        ));
    }
    let (first, mut first_events) = open(&core, &host, socket).await.unwrap();
    let (second, mut second_events) = open(&core, &host, socket).await.unwrap();
    first.detach();
    closed(&mut first_events, CloseReason::Detached).await;
    let snapshot = second.snapshot().await.unwrap();
    assert_eq!(snapshot.identity, Some(IDENTITY));
    let pane = &snapshot.windows[0].panes[0];
    assert_eq!(pane.title, "shell café".as_bytes());
    assert_eq!(
        pane.command,
        Some(PaneCommand {
            command: "bash".into(),
            in_mode: false,
            mode: None,
        })
    );
    assert_eq!(pane.seed_rows, [b"current".to_vec()]);

    core.shutdown().await.unwrap();
    closed(&mut second_events, CloseReason::Detached).await;
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn losing_the_stream_during_seed_or_after_attach_reopens_on_a_fresh_connection() {
    let host = host("fake");
    let (allow_drop, mut lost_stream) = gate();
    let (ready_to_send, mut opened) = gate();
    let broken_seed = vec![
        Step::Send(tntmux_testkit::tmux::reply("")),
        Step::ExpectPrefix("display-message -p '#{session_id}".into()),
        Step::ExpectPrefix("list-windows".into()),
        Step::ExpectPrefix("list-panes".into()),
        Step::ExpectPrefix("refresh-client -B 'tntmux-ptitle:".into()),
        Step::ExpectPrefix("refresh-client -B 'tntmux-pcmd:".into()),
    ];
    let mut first_seed = seed(123, "old");
    first_seed.push(Step::Pause(allow_drop));
    let mut next_seed = seed(123, "fresh");
    next_seed.push(Step::Pause(ready_to_send));
    next_seed.push(Step::Send(b"%output %0 after\n".to_vec()));
    detach(&mut next_seed);
    let (core, script) = client(vec![
        connect(
            &host,
            vec![listing(None, 123), attach(None, broken_seed, None)],
        ),
        connect(
            &host,
            vec![listing(None, 123), attach(None, first_seed, None)],
        ),
        connect(
            &host,
            vec![listing(None, 123), attach(None, next_seed, Some(0))],
        ),
    ]);
    assert!(matches!(
        open(&core, &host, None).await,
        Err(CoreError::TransportLost(_))
    ));
    let (first, mut events) = open(&core, &host, None).await.unwrap();
    assert_eq!(
        first.snapshot().await.unwrap().windows[0].panes[0].seed_rows,
        [b"old".to_vec()]
    );
    lost_stream.reached().await;
    lost_stream.release();
    closed(&mut events, CloseReason::TransportLost).await;
    assert!(matches!(
        first.snapshot().await,
        Err(CoreError::TransportLost(_))
    ));

    let (replacement, mut events) = open(&core, &host, None).await.unwrap();
    let new = replacement.snapshot().await.unwrap();
    assert_eq!(new.windows[0].panes[0].seed_rows, [b"fresh".to_vec()]);
    opened.reached().await;
    opened.release();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::PaneDelta {
            pane: PaneId(0),
            bytes: b"after".to_vec()
        }
    );
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn pool_reuses_a_connection_invalidates_it_and_cancels_exec_at_suspend() {
    let host = host("fake");
    let argv = args(&["echo", "ready"]);
    let (pending, entered, cancelled) = Call::pending_exec(argv.clone());
    let (core, script) = client(vec![
        connect_raw(
            &host,
            vec![
                Call::output(argv.clone(), b"one"),
                Call::output(argv.clone(), b"two"),
                Call::Exec {
                    argv: argv.clone(),
                    result: Err(TransportError::ConnectionDead),
                },
            ],
        ),
        connect_raw(&host, vec![pending]),
        connect_raw(&host, vec![Call::output(argv.clone(), b"after")]),
    ]);
    for result in [b"one", b"two"] {
        assert_eq!(core.exec(&host, &argv).await.unwrap().stdout, result);
    }
    assert!(matches!(
        core.exec(&host, &argv).await,
        Err(CoreError::Transport(TransportError::ConnectionDead))
    ));

    let (result, ()) = tokio::join!(core.exec(&host, &argv), async {
        timeout(QUICK, entered).await.unwrap().unwrap();
        core.suspend().await.unwrap();
        timeout(QUICK, cancelled).await.unwrap().unwrap();
    });
    assert!(matches!(result, Err(CoreError::Closed)));
    assert_eq!(core.exec(&host, &argv).await.unwrap().stdout, b"after");
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn sizing_waits_for_confirmed_geometry_and_releasing_a_lease_removes_its_pin() {
    let host = host("fake");
    let (check_size, mut resize_reply) = gate();
    let (check_release, mut pin_release) = gate();
    let mut stream = seed(123, "before");
    answer(&mut stream, "resize-window -t @0 -x 90 -y 25", "");
    stream.push(Step::ExpectPrefix("list-windows -F ".into()));
    stream.push(Step::Pause(check_size));
    stream.push(Step::Send(tntmux_testkit::tmux::reply(&window_row(
        0,
        0,
        true,
        0,
        (90, 25),
        "main",
    ))));
    capture(&mut stream, 0, NORMAL_MODES, "resized");
    stream.push(Step::Expect(
        "set-window-option -t @0 window-size latest".into(),
    ));
    stream.push(Step::Pause(check_release));
    stream.push(Step::Send(tntmux_testkit::tmux::reply("")));
    answer_prefix(
        &mut stream,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "main"),
    );
    capture(&mut stream, 0, NORMAL_MODES, "released");
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![
            listing(None, 123),
            attach(None, stream, Some(0)),
            listing(None, 123),
        ],
    )]);
    let (first, _) = open(&core, &host, None).await.unwrap();
    let (other, _) = open(&core, &host, None).await.unwrap();
    let resize = first.size_window(WindowId(0), Some((90, 25)), true);
    tokio::pin!(resize);
    tokio::select! {
        biased;
        result = &mut resize => panic!("resize returned before geometry: {result:?}"),
        () = resize_reply.reached() => {}
    }
    assert!(
        timeout(Duration::from_millis(1), &mut resize)
            .await
            .is_err()
    );
    resize_reply.release();
    assert_eq!(resize.await.unwrap(), (90, 25));
    assert_eq!(
        first.snapshot().await.unwrap().windows[0].panes[0].seed_rows,
        [b"resized".to_vec()]
    );

    assert!(matches!(
        other
            .rename_window(WindowId(0), "another owner's window".into())
            .await,
        Err(CoreError::Rejected(Rejection::NotWindowOwner))
    ));
    first.detach();
    pin_release.reached().await;
    pin_release.release();
    // A query after release confirms the sibling can still use the channel.
    assert!(!other.snapshot().await.unwrap().windows.is_empty());
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn skip_pauses_and_the_next_snapshot_waits_for_new_capture() {
    let host = host("fake");
    let (hold_capture, mut capture_ready) = gate();
    let mut stream = seed(123, "before");
    answer(&mut stream, "refresh-client -A '%0:pause'", "");
    answer(&mut stream, "refresh-client -A '%0:continue'", "");
    stream.push(Step::Pause(hold_capture));
    capture(&mut stream, 0, NORMAL_MODES, "fresh");
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, _) = open(&core, &host, None).await.unwrap();
    lease.set_output_window(Some(WindowId(0))).await.unwrap();
    lease.skip_output().await.unwrap();
    let snapshot = lease.snapshot();
    tokio::pin!(snapshot);
    tokio::select! {
        biased;
        result = &mut snapshot => panic!("snapshot returned before capture: {result:?}"),
        () = capture_ready.reached() => {}
    }
    assert!(
        timeout(Duration::from_millis(1), &mut snapshot)
            .await
            .is_err()
    );
    capture_ready.release();
    let snapshot = snapshot.await.unwrap();
    let pane = &snapshot.windows[0].panes[0];
    assert_eq!(pane.seed_rows, [b"fresh".to_vec()]);
    assert!(!pane.paused);
    assert!(pane.deltas.is_empty());
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn input_gap_paste_and_remote_session_exit_use_the_same_channel() {
    let host = host("fake");
    let mut stream = seed(123, "");
    answer(&mut stream, "send-keys -t %0 -H 78", "");
    answer(&mut stream, "run-shell -d 0.008", "");
    answer(&mut stream, "send-keys -t %0 -H 0d", "");
    answer(
        &mut stream,
        "send-keys -t %0 -H 1b 5b 32 30 30 7e 79 1b 5b 32 30 31 7e",
        "",
    );
    answer(&mut stream, "kill-session -t $0", "");
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, mut events) = open(&core, &host, None).await.unwrap();
    let gap = Duration::from_millis(8);
    lease
        .send_bytes(PaneId(0), b"x".to_vec(), gap)
        .await
        .unwrap();
    lease
        .send_bytes(PaneId(0), b"\r".to_vec(), gap)
        .await
        .unwrap();
    lease
        .send_paste(PaneId(0), b"y".to_vec(), true)
        .await
        .unwrap();
    lease.kill_session().await.unwrap();
    closed(&mut events, CloseReason::RemoteExit).await;
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn empty_server_is_distinct_from_dead_transport_when_listing() {
    let host = host("fake");
    let Call::Exec { argv, .. } = listing(None, 123) else {
        unreachable!()
    };
    let (core, script) = client(vec![
        connect(
            &host,
            vec![Call::Exec {
                argv: argv.clone(),
                result: Err(TransportError::ConnectionDead),
            }],
        ),
        connect(
            &host,
            vec![Call::Exec {
                argv,
                result: Ok(ExecOutput {
                    exit_code: Some(1),
                    stdout: Vec::new(),
                    stderr: b"no server running on /tmp/tmux/default\n".to_vec(),
                }),
            }],
        ),
    ]);
    assert!(matches!(
        core.list_sessions(&host, None).await,
        Err(CoreError::Transport(TransportError::ConnectionDead))
    ));
    assert!(core.list_sessions(&host, None).await.unwrap().is_empty());
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn listing_retains_the_failed_exit_status_and_malformed_row() {
    let host = host("fake");
    let Call::Exec { argv, .. } = listing(None, 123) else {
        unreachable!()
    };
    let (core, script) = client(vec![connect(
        &host,
        vec![
            Call::Exec {
                argv: argv.clone(),
                result: Ok(ExecOutput {
                    exit_code: Some(7),
                    stdout: Vec::new(),
                    stderr: b"listing refused".to_vec(),
                }),
            },
            Call::output(argv, b"$0 invalid row"),
        ],
    )]);
    let error = core.list_sessions(&host, None).await.unwrap_err();
    assert_eq!(error.retry_class(), RetryClass::Transient);
    assert!(matches!(
        error,
        CoreError::Remote { failure: RemoteFailure::Other, exit_code: Some(7), stderr }
        if stderr == b"listing refused"
    ));
    assert!(matches!(
        core.list_sessions(&host, None).await,
        Err(CoreError::Protocol(ProtocolFailure::MalformedSessionRow(line)))
        if line == b"$0 invalid row"
    ));
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn attach_distinguishes_stream_loss_from_remote_refusal() {
    let host = host("fake");
    let (core, script) = client(vec![
        connect(&host, vec![listing(None, 123), attach(None, vec![], None)]),
        connect(
            &host,
            vec![listing(None, 123), attach(None, vec![], Some(7))],
        ),
        connect(
            &host,
            vec![
                listing(None, 123),
                attach(
                    None,
                    vec![Step::Send(
                        b"%begin 1 0 1\ncan't find session: work\n%error 1 0 1\n".to_vec(),
                    )],
                    None,
                ),
            ],
        ),
    ]);
    assert!(matches!(
        open(&core, &host, None).await,
        Err(CoreError::TransportLost(None))
    ));
    assert!(matches!(
        open(&core, &host, None).await,
        Err(CoreError::Remote { failure: RemoteFailure::Other, exit_code: Some(7), stderr })
        if stderr.is_empty()
    ));
    assert!(matches!(
        open(&core, &host, None).await,
        Err(CoreError::Remote {
            failure: RemoteFailure::SessionNotFound { name: Some(name) },
            exit_code: None,
            ..
        }) if name == "work"
    ));
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn pane_continue_recaptures_and_preserves_typed_notifications() {
    let host = host("fake");
    let (trigger, mut ready) = gate();
    let mut stream = seed(123, "old");
    stream.push(Step::Pause(trigger));
    stream.push(Step::Send(
        b"%window-renamed @0 named\n%session-renamed $0 work\n%pause %0\n".to_vec(),
    ));
    answer(&mut stream, "refresh-client -A '%0:continue'", "");
    capture(
        &mut stream,
        0,
        "1\t0\t0\t1\t0\t2\t3\t0\t1\t1\t1\tblock\t0",
        "restored",
    );
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, mut events) = open(&core, &host, None).await.unwrap();
    ready.reached().await;
    ready.release();
    assert!(matches!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::WindowRenamed {
            window: WindowId(0),
            ..
        })
    ));
    assert!(matches!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::SessionRenamed { .. })
    ));
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::PanePaused { pane: PaneId(0) })
    );
    lease.continue_pane(PaneId(0)).await.unwrap();
    assert!(matches!(
        timeout(QUICK, events.recv()).await.unwrap(),
        Delivery::ResyncRequired { .. }
    ));
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::PaneContinued { pane: PaneId(0) })
    );
    assert_eq!(
        lease.snapshot().await.unwrap().windows[0].panes[0].seed_rows,
        [b"restored".to_vec()]
    );
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn refresh_paused_pane_returns_updated_snapshot_while_keeping_pane_paused() {
    let host = host("fake");
    let (trigger, mut ready) = gate();
    let mut stream = seed(123, "initial");
    stream.push(Step::Pause(trigger));
    stream.push(Step::Send(b"%pause %0\n".to_vec()));
    capture(
        &mut stream,
        0,
        "0\t0\t0\t0\t0\t0\t0\t1\t0\t0\t\t\t",
        "periodic frame",
    );
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, mut events) = open(&core, &host, None).await.unwrap();
    ready.reached().await;
    ready.release();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::PanePaused { pane: PaneId(0) })
    );
    let refreshed = lease.refresh_paused_pane(PaneId(0)).await.unwrap();
    let pane = &refreshed.windows[0].panes[0];
    assert!(pane.paused, "pane remains paused in tmux");
    assert_eq!(pane.seed_rows, [b"periodic frame".to_vec()]);
    // No ResyncRequired was queued for the paused refresh.
    assert!(
        timeout(Duration::from_millis(20), events.recv())
            .await
            .is_err()
    );
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn exit_pane_mode_writes_cancel_and_emits_updated_pane_command() {
    let host = host("fake");
    let (trigger, mut ready) = gate();
    let mut stream = seed(123, "working");
    stream.push(Step::Pause(trigger));
    stream.push(Step::Send(
        b"%subscription-changed tntmux-pcmd $0 @0 0 %0 : 1:copy-mode agy\n".to_vec(),
    ));
    answer(&mut stream, "copy-mode -q -t %0", "");
    answer_prefix(&mut stream, "display-message -p -t %0 '", "0 agy");
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, mut events) = open(&core, &host, None).await.unwrap();
    ready.reached().await;
    ready.release();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::PaneMetadata(PaneMetadata::Command {
            pane: PaneId(0),
            command: PaneCommand {
                command: "agy".into(),
                in_mode: true,
                mode: Some("copy-mode".into()),
            },
        })
    );
    lease.exit_pane_mode(PaneId(0)).await.unwrap();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::PaneMetadata(PaneMetadata::Command {
            pane: PaneId(0),
            command: PaneCommand {
                command: "agy".into(),
                in_mode: false,
                mode: None,
            },
        })
    );
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn session_mutations_correlate_results_and_keep_window_ownership() {
    let host = host("fake");
    let mut stream = seed(123, "working");
    answer(&mut stream, "resize-window -t @0 -x 80 -y 24", "");
    answer_prefix(
        &mut stream,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "main"),
    );

    answer(&mut stream, "rename-window -t @0 -- 'renamed'", "");
    answer_prefix(
        &mut stream,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "renamed"),
    );
    answer_prefix(
        &mut stream,
        "list-panes -s -F ",
        "%0\t@0\t0 bash\tshell café",
    );
    answer(&mut stream, "rename-session -t $0 -- 'new work'", "");
    answer_prefix(
        &mut stream,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "renamed"),
    );
    answer_prefix(
        &mut stream,
        "list-panes -s -F ",
        "%0\t@0\t0 bash\tshell café",
    );

    for command in ["kill-pane -t %0", "kill-window -t @0"] {
        stream.push(Step::Expect(command.into()));
        stream.push(Step::Send(
            b"%begin 1 0 1\ncommand denied\n%error 1 0 1\n".to_vec(),
        ));
    }
    answer(
        &mut stream,
        "set-window-option -t @0 window-size latest",
        "",
    );
    answer_prefix(
        &mut stream,
        "list-windows -F ",
        &window_row(0, 0, true, 0, (80, 24), "renamed"),
    );
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![
            listing(None, 123),
            attach(None, stream, Some(0)),
            listing(None, 123),
        ],
    )]);
    let (owner, _) = open(&core, &host, None).await.unwrap();
    let (sibling, _) = open(&core, &host, None).await.unwrap();
    assert_eq!(
        owner
            .size_window(WindowId(0), Some((80, 24)), true)
            .await
            .unwrap(),
        (80, 24)
    );
    assert!(matches!(
        owner.kill_pane(PaneId(99)).await,
        Err(CoreError::PaneGone)
    ));
    assert!(matches!(
        owner.kill_window(WindowId(99)).await,
        Err(CoreError::WindowGone)
    ));
    for denied in [
        sibling.kill_pane(PaneId(0)).await,
        sibling.kill_window(WindowId(0)).await,
    ] {
        assert!(matches!(
            denied,
            Err(CoreError::Rejected(Rejection::NotWindowOwner))
        ));
    }
    owner
        .rename_window(WindowId(0), "renamed".into())
        .await
        .unwrap();
    sibling.rename_session("new work".into()).await.unwrap();
    for rejected in [
        owner.kill_pane(PaneId(0)).await,
        owner.kill_window(WindowId(0)).await,
    ] {
        assert!(
            matches!(rejected, Err(CoreError::Rejected(Rejection::Command(bytes))) if bytes == b"command denied")
        );
    }
    assert_eq!(
        owner.size_window(WindowId(0), None, false).await.unwrap(),
        (80, 24)
    );
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn topology_and_subscription_notifications_keep_the_lease_bound_to_its_session() {
    let host = host("fake");
    let (send_add, mut ready) = gate();
    let (send_close, mut pinned) = gate();
    let (move_client, mut released) = gate();
    let mut stream = seed(123, "first pane");
    let windows = [
        window_row(0, 0, true, 0, (80, 24), "main"),
        window_row(1, 1, false, 1, (80, 24), "new"),
    ]
    .join("\n");
    stream.push(Step::Pause(send_add));
    stream.push(Step::Send(b"%window-add @1\n".to_vec()));
    answer_prefix(&mut stream, "list-windows -F ", &windows);
    answer_prefix(
        &mut stream,
        "list-panes -s -F ",
        "%0\t@0\t0 bash\tshell café\n%1\t@1\t0 bash\tother shell",
    );
    capture(&mut stream, 1, NORMAL_MODES, "second pane");
    stream.push(Step::Send(
        b"%subscription-changed tntmux-pcmd $0 @0 0 %0 : 2 malformed\n%subscription-changed tntmux-ptitle $0 @0 0 %0 : updated title\n".to_vec(),
    ));
    answer(&mut stream, "resize-window -t @1 -x 80 -y 24", "");
    answer_prefix(&mut stream, "list-windows -F ", &windows);
    stream.push(Step::Pause(send_close));
    stream.push(Step::Send(b"%window-close @1\n".to_vec()));
    stream.push(Step::Pause(move_client));
    stream.push(Step::Send(b"%session-changed $1 elsewhere\n".to_vec()));
    detach(&mut stream);
    let (core, script) = client(vec![connect(
        &host,
        vec![listing(None, 123), attach(None, stream, Some(0))],
    )]);
    let (lease, mut events) = open(&core, &host, None).await.unwrap();
    ready.reached().await;
    ready.release();
    let Delivery::Event(added, _) = timeout(QUICK, events.recv()).await.unwrap() else {
        panic!("expected a window-add event")
    };
    assert_eq!(
        added.event,
        SessionEvent::Structure(StructureChange::WindowAdded {
            window: WindowId(1)
        })
    );
    let Delivery::Event(title, previous) = timeout(QUICK, events.recv()).await.unwrap() else {
        panic!("expected a title event")
    };
    assert_eq!(previous, added.sequence);
    assert_eq!(title.sequence, added.sequence + 2);
    assert_eq!(
        title.event,
        SessionEvent::PaneMetadata(PaneMetadata::Title {
            pane: PaneId(0),
            title: b"updated title".to_vec(),
        })
    );
    let snapshot = lease.snapshot().await.unwrap();
    assert_eq!(snapshot.windows[0].panes[0].title, b"updated title");
    assert_eq!(
        snapshot.windows[0].panes[0]
            .command
            .as_ref()
            .unwrap()
            .command,
        "bash"
    );

    assert_eq!(
        lease
            .size_window(WindowId(1), Some((80, 24)), true)
            .await
            .unwrap(),
        (80, 24)
    );
    pinned.reached().await;
    pinned.release();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::WindowRemoved {
            window: WindowId(1)
        })
    );
    assert_eq!(
        lease.size_window(WindowId(1), None, false).await.unwrap(),
        (0, 0)
    );
    released.reached().await;
    released.release();
    assert_eq!(
        next_event(&mut events).await,
        SessionEvent::Structure(StructureChange::SessionChanged {
            session: tntmux_core::control::frame::SessionId(1),
            name: b"elsewhere".to_vec(),
        })
    );
    closed(&mut events, CloseReason::RemoteExit).await;
    core.shutdown().await.unwrap();
    script.finish().await;
}

#[tokio::test(start_paused = true)]
async fn tmux_version_floor_rejects_old_versions_and_caches_supported_ones() {
    let host = host("fake");
    let true_argv = args(&["true"]);
    let custom_tmux = args(&["tmux", "-u", "list-windows"]);
    let (core, script) = client(vec![connect_raw(
        &host,
        vec![
            // Raw exec runs without probing tmux -V.
            Call::output(true_argv.clone(), b""),
            // 3.1c is refused with formatted found version and RetryClass::NeedsUser.
            version("tmux 3.1c"),
            // Unparseable version reports `found: None` without leaking raw stdout.
            version("tmux master"),
            // Missing tmux (exit 127) stays TmuxMissing rather than TmuxTooOld.
            Call::Exec {
                argv: args(&["tmux", "-V"]),
                result: Ok(ExecOutput {
                    exit_code: Some(127),
                    stdout: Vec::new(),
                    stderr: b"sh: tmux: not found\n".to_vec(),
                }),
            },
            // Retry after upgrading to 3.2a succeeds and caches on the pooled connection.
            version("tmux 3.2a"),
            listing(None, 123),
            // Subsequent list_sessions and exec_tmux reuse the cached check with no extra tmux -V.
            listing(None, 123),
            Call::output(custom_tmux.clone(), b"ok\n"),
        ],
    )]);

    assert!(core.exec(&host, &true_argv).await.unwrap().success());

    let old = core.list_sessions(&host, None).await.unwrap_err();
    assert_eq!(old.retry_class(), RetryClass::NeedsUser);
    assert!(matches!(
        old,
        CoreError::Remote {
            failure: RemoteFailure::TmuxTooOld { found: Some(ref v) },
            ..
        } if v == "3.1"
    ));

    let unknown = core.exec_tmux(&host, &custom_tmux).await.unwrap_err();
    assert_eq!(unknown.retry_class(), RetryClass::NeedsUser);
    assert!(matches!(
        unknown,
        CoreError::Remote {
            failure: RemoteFailure::TmuxTooOld { found: None },
            ..
        }
    ));

    let missing = core.list_sessions(&host, None).await.unwrap_err();
    assert!(matches!(
        missing,
        CoreError::Remote {
            failure: RemoteFailure::TmuxMissing,
            ..
        }
    ));

    assert_eq!(core.list_sessions(&host, None).await.unwrap().len(), 1);
    assert_eq!(core.list_sessions(&host, None).await.unwrap().len(), 1);
    assert_eq!(
        core.exec_tmux(&host, &custom_tmux).await.unwrap().stdout,
        b"ok\n"
    );

    // Suspending cancels an in-flight tmux -V probe cleanly and clears the pooled connection.
    core.suspend().await.unwrap();
    core.shutdown().await.unwrap();
    script.finish().await;

    let (pending, entered, cancelled) = Call::pending_exec(args(&["tmux", "-V"]));
    let (core, script) = client(vec![
        connect_raw(&host, vec![pending]),
        connect_raw(&host, vec![version("tmux 3.6"), listing(None, 123)]),
    ]);
    let (result, ()) = tokio::join!(core.list_sessions(&host, None), async {
        timeout(QUICK, entered).await.unwrap().unwrap();
        core.suspend().await.unwrap();
        timeout(QUICK, cancelled).await.unwrap().unwrap();
    });
    assert!(matches!(result, Err(CoreError::Closed)));
    assert_eq!(core.list_sessions(&host, None).await.unwrap().len(), 1);
    core.shutdown().await.unwrap();
    script.finish().await;
}
