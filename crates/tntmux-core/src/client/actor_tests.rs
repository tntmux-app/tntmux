use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

use tokio::io::AsyncWriteExt;
use tokio::sync::oneshot;

use crate::control::frame::{FrameParser, PaneId, SessionId, WindowId};
use crate::failure::{BusyReason, InvalidArgument, Rejection};
use crate::transport::{ExecStream, Host};

use super::actor::{ActorCommand, PaneEdit};
use super::attach::{StartedSession, attach_argv};
use super::error::CoreError;
use super::fixtures_tests::{CountingTransport, FakeConnection, seeded_model};
use super::task::start_session_actor;
use super::{CoreClient, SessionKey};

#[tokio::test]
async fn actor_enforces_lease_ack_geometry_and_close_one_isolation() {
    use tokio::io::{AsyncBufReadExt, BufReader};
    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host::default(),
        socket_name: None,
        session: SessionId(0),
    };
    assert!(attach_argv(&key).ends_with(&["-f".into(), "ignore-size".into()]));
    let layout = "80x24,0,0{39x24,0,0,7,40x24,40,0,8}";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "baseline"), (8, 2, "right")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let control = start_session_actor(
        key,
        Arc::new(FakeConnection),
        Arc::clone(&client.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (first, _events) = control.register().await.unwrap();
    let first = Arc::new(first);
    let (second, _events) = control.register().await.unwrap();
    let mut lines = BufReader::new(stdin_peer).lines();
    let operation = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(
            async move { first.size_window(WindowId(2), Some((80, 24)), true).await },
        )
    };
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "resize-window -t @2 -x 80 -y 24"
    );
    assert!(
        !operation.is_finished(),
        "write completion is not a server acknowledgement"
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    assert!(
        !operation.is_finished(),
        "command ack alone is not confirmed geometry"
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    assert_eq!(operation.await.unwrap(), (80, 24));
    let token = first.snapshot().await.unwrap().windows[0]
        .layout_token
        .clone();
    let (abandoned, waiter) = oneshot::channel();
    drop(waiter);
    control
        .tx
        .send(ActorCommand::PaneEdit {
            subscriber: first.subscriber,
            window: WindowId(2),
            token: token.clone(),
            edit: PaneEdit::Swap {
                source: PaneId(8),
                destination: PaneId(7),
            },
            reply: abandoned,
        })
        .unwrap();
    assert!(matches!(
        second
            .swap_panes(WindowId(2), token.clone(), PaneId(7), PaneId(8))
            .await,
        Err(CoreError::Rejected(Rejection::NotWindowOwner))
    ));
    assert!(
        first
            .swap_panes(WindowId(2), "stale".into(), PaneId(7), PaneId(8))
            .await
            .is_err()
    );
    let swap = {
        let first = Arc::clone(&first);
        let token = token.clone();
        tntmux_testkit::spawn(async move {
            first
                .swap_panes(WindowId(2), token, PaneId(7), PaneId(8))
                .await
        })
    };
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "swap-pane -d -s %7 -t %8"
    );
    assert!(!swap.is_finished());
    swap.abort();
    swap.cancelled().await;
    assert!(
        first
            .size_window(WindowId(2), Some((90, 25)), false)
            .await
            .is_err()
    );
    assert!(
        first
            .resize_divider(WindowId(2), token.clone(), 0, 1)
            .await
            .is_err()
    );
    assert!(
        first
            .swap_panes(WindowId(2), token.clone(), PaneId(7), PaneId(8))
            .await
            .is_err()
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    assert!(
        first
            .swap_panes(WindowId(2), token.clone(), PaneId(7), PaneId(8))
            .await
            .is_err()
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    // A fresh snapshot is serialized after the refresh, before the next edit.
    first.snapshot().await.unwrap();
    // A split and a zoom go out as tmux commands and wait for the window's geometry, as a swap does.
    for (command, expected) in [
        (
            PaneEdit::Split {
                pane: PaneId(7),
                beside: true,
            },
            "split-window -d -h -t %7",
        ),
        (PaneEdit::Zoom { pane: PaneId(8) }, "resize-pane -Z -t %8"),
    ] {
        let edit = {
            let first = Arc::clone(&first);
            let token = token.clone();
            tntmux_testkit::spawn(async move {
                match command {
                    PaneEdit::Split { pane, beside } => {
                        first.split_pane(WindowId(2), token, pane, beside).await
                    }
                    PaneEdit::Zoom { pane } => first.zoom_pane(WindowId(2), token, pane).await,
                    PaneEdit::Swap { .. } => unreachable!(),
                }
            })
        };
        assert_eq!(lines.next_line().await.unwrap().unwrap(), expected);
        stdout_peer
            .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
            .await
            .unwrap();
        assert!(
            lines
                .next_line()
                .await
                .unwrap()
                .unwrap()
                .starts_with("list-windows")
        );
        assert!(
            !edit.is_finished(),
            "command ack alone is not confirmed geometry"
        );
        stdout_peer
            .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
            .await
            .unwrap();
        edit.await.unwrap();
        first.snapshot().await.unwrap();
    }
    assert!(matches!(
        second
            .resize_divider(WindowId(2), token.clone(), 0, 3)
            .await,
        Err(CoreError::Rejected(Rejection::NotWindowOwner))
    ));
    assert!(
        first
            .resize_divider(WindowId(2), "stale".into(), 0, 3)
            .await
            .is_err()
    );
    let divider = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(async move { first.resize_divider(WindowId(2), token, 0, 3).await })
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("display-message")
    );
    divider.abort();
    divider.cancelled().await;
    assert!(matches!(
        first.size_window(WindowId(2), Some((90, 25)), false).await,
        Err(CoreError::Busy(BusyReason::Sizing))
    ));
    stdout_peer
        .write_all(b"%begin 1 0 1\noff\n%end 1 0 1\n")
        .await
        .unwrap();
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "resize-pane -t %7 -R 3"
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    first.snapshot().await.unwrap();
    assert!(matches!(
        second.size_window(WindowId(2), Some((80, 24)), true).await,
        Err(CoreError::Rejected(Rejection::NotWindowOwner))
    ));
    assert!(matches!(
        first.size_window(WindowId(9), Some((80, 24)), true).await,
        Err(CoreError::WindowGone)
    ));
    assert!(matches!(
        first.size_window(WindowId(2), None, true).await,
        Err(CoreError::InvalidArgument(InvalidArgument::Grid))
    ));
    assert!(matches!(
        first.size_window(WindowId(2), Some((1, 24)), false).await,
        Err(CoreError::InvalidArgument(InvalidArgument::Grid))
    ));
    let operation = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(async move {
            first.size_window(WindowId(2), Some((100, 30)), false).await
        })
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("resize-window")
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    assert!(matches!(
        operation.await,
        Err(CoreError::Rejected(Rejection::GridNotApplied))
    ));
    // A cancelled caller cannot strand ownership or let a late reply satisfy
    // another request. Release queues behind its still-pending wire replies.
    let cancelled = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(
            async move { first.size_window(WindowId(2), Some((90, 25)), false).await },
        )
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("resize-window")
    );
    cancelled.abort();
    cancelled.cancelled().await;
    assert!(matches!(
        first.size_window(WindowId(2), Some((80, 24)), false).await,
        Err(CoreError::Busy(BusyReason::Sizing))
    ));
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    // Snapshot waits until the outstanding reply is fully reconciled.
    first.snapshot().await.unwrap();
    let release = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(async move { first.size_window(WindowId(2), None, false).await })
    };
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "set-window-option -t @2 window-size latest"
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    for _ in 0..1 {
        assert!(
            lines
                .next_line()
                .await
                .unwrap()
                .unwrap()
                .starts_with("list-windows")
        );
    }
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    assert_eq!(release.await.unwrap(), (80, 24));
    let reacquire = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(
            async move { first.size_window(WindowId(2), Some((100, 30)), true).await },
        )
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("resize-window")
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    assert!(matches!(
        reacquire.await,
        Err(CoreError::Rejected(Rejection::GridNotApplied))
    ));
    // A failed edit still owns cleanup: it may have changed the server before a query failed.
    let token = first.snapshot().await.unwrap().windows[0]
        .layout_token
        .clone();
    let unsent = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(async move { first.resize_divider(WindowId(2), token, 0, 2).await })
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("display-message")
    );
    first.detach();
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "set-window-option -t @2 window-size latest"
    );
    assert!(matches!(unsent.await, Err(CoreError::Closed)));
    stdout_peer
        .write_all(b"%begin 1 0 1\noff\n%end 1 0 1\n%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    // The release query, never a delayed resize-pane after losing ownership.
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    let (_barrier, _events) = control.register().await.unwrap();
    assert!(!control.closed.load(Ordering::SeqCst));
    assert!(!second.detached.load(Ordering::SeqCst));
    assert!(matches!(
        first.size_window(WindowId(2), Some((80, 24)), true).await,
        Err(CoreError::Closed)
    ));
    control.force_abort();
}

#[tokio::test]
async fn refresh_paused_pane_handles_unpaused_detached_error_and_broken_stream() {
    use tokio::io::{AsyncBufReadExt, BufReader};

    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host::default(),
        socket_name: None,
        session: SessionId(0),
    };
    let layout = "80x24,0,0,7";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "baseline")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let control = start_session_actor(
        key.clone(),
        Arc::new(FakeConnection),
        Arc::clone(&client.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (lease, _events) = control.register().await.unwrap();
    let lease = Arc::new(lease);
    let mut lines = BufReader::new(stdin_peer).lines();

    // Unpaused pane returns the current snapshot immediately without issuing capture-pane.
    let unpaused = lease.refresh_paused_pane(PaneId(7)).await.unwrap();
    assert_eq!(unpaused.windows.len(), 1);

    // Unknown subscriber returns CoreError::Closed.
    let (reply_tx, reply_rx) = oneshot::channel();
    control
        .tx
        .send(ActorCommand::RefreshPausedPane {
            subscriber: 999,
            pane: PaneId(7),
            reply: reply_tx,
        })
        .unwrap();
    assert!(matches!(reply_rx.await.unwrap(), Err(CoreError::Closed)));

    // An output error on the client surfaces immediately from refresh_paused_pane.
    let vis_task = {
        let lease = Arc::clone(&lease);
        tntmux_testkit::spawn(async move { lease.set_output_window(None).await })
    };
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("refresh-client")
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\nvisibility failed\n%error 1 0 1\n")
        .await
        .unwrap();
    assert!(matches!(
        vis_task.await,
        Err(CoreError::Rejected(Rejection::Visibility(_)))
    ));
    assert!(matches!(
        lease.refresh_paused_pane(PaneId(7)).await,
        Err(CoreError::Rejected(Rejection::Visibility(_)))
    ));
    control.force_abort();

    // Broken transport while issuing a paused capture surfaces CoreError::TransportLost.
    let model = seeded_model(&window, &[(7, 2, "baseline")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let control = start_session_actor(
        key,
        Arc::new(FakeConnection),
        Arc::clone(&client.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (lease, mut events) = control.register().await.unwrap();
    stdout_peer.write_all(b"%pause %7\n").await.unwrap();
    let _ = events.recv().await;
    drop(stdin_peer);
    assert!(matches!(
        lease.refresh_paused_pane(PaneId(7)).await,
        Err(CoreError::TransportLost(None))
    ));
    control.force_abort();
}

#[tokio::test]
async fn passive_window_claim_allows_edits_without_resizing_and_sends_no_release_on_detach() {
    use tokio::io::{AsyncBufReadExt, BufReader};

    let client = CoreClient::new(Arc::new(CountingTransport {
        connects: AtomicUsize::new(0),
    }));
    let key = SessionKey {
        host: Host::default(),
        socket_name: None,
        session: SessionId(0),
    };
    let layout = "80x24,0,0,7";
    let layout = format!(
        "{:04x},{layout}",
        crate::control::layout::layout_checksum(layout)
    );
    let window = format!("@2\t2\t1\t{layout}\t{layout}\twork");
    let model = seeded_model(&window, &[(7, 2, "baseline")]);
    let (stdin, stdin_peer) = tokio::io::duplex(4096);
    let (stdout, mut stdout_peer) = tokio::io::duplex(4096);
    let control = start_session_actor(
        key,
        Arc::new(FakeConnection),
        Arc::clone(&client.inner.connections),
        StartedSession {
            stream: ExecStream::new(
                Box::new(stdin),
                Box::new(stdout),
                Box::new(tokio::io::empty()),
                std::future::ready(Ok(None)),
            ),
            parser: FrameParser::new(),
            client: model,
        },
    );
    let (first, _events1) = control.register().await.unwrap();
    let first = Arc::new(first);
    let (second, _events2) = control.register().await.unwrap();
    let mut lines = BufReader::new(stdin_peer).lines();

    // Unknown window fails with WindowGone.
    assert!(matches!(
        first.claim_window(WindowId(99)).await,
        Err(CoreError::WindowGone)
    ));
    // Claiming @2 succeeds with zero tmux commands; another lease is rejected as NotWindowOwner.
    first.claim_window(WindowId(2)).await.unwrap();
    assert!(matches!(
        second.claim_window(WindowId(2)).await,
        Err(CoreError::Rejected(Rejection::NotWindowOwner))
    ));
    // Unknown subscriber fails with Closed.
    let (reply_tx, reply_rx) = oneshot::channel();
    control
        .tx
        .send(ActorCommand::ClaimWindow {
            subscriber: 999,
            window: WindowId(2),
            reply: reply_tx,
        })
        .unwrap();
    assert!(matches!(reply_rx.await.unwrap(), Err(CoreError::Closed)));

    // Passive owner can rename the window without ever pinning/resizing it.
    let rename = {
        let first = Arc::clone(&first);
        tntmux_testkit::spawn(
            async move { first.rename_window(WindowId(2), "renamed".into()).await },
        )
    };
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "rename-window -t @2 -- 'renamed'"
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    rename.await.unwrap();

    // Releasing a passively claimed window sends no `set-window-option window-size latest`.
    assert_eq!(
        first.size_window(WindowId(2), None, false).await.unwrap(),
        (0, 0)
    );
    // Second lease can now claim @2, and claiming fails with Busy(Sizing) while a release is pending.
    second.claim_window(WindowId(2)).await.unwrap();
    let second = Arc::new(second);
    let pin = {
        let second = Arc::clone(&second);
        tntmux_testkit::spawn(
            async move { second.size_window(WindowId(2), Some((80, 24)), true).await },
        )
    };
    // Drain the post-rename structure refresh (list-windows + list-panes), then answer resize-window.
    loop {
        let line = lines.next_line().await.unwrap().unwrap();
        if line.starts_with("list-windows") {
            stdout_peer
                .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
                .await
                .unwrap();
        } else if line.starts_with("list-panes") {
            stdout_peer
                .write_all(b"%begin 1 0 1\n%7\t@2\t0 bash\t\n%end 1 0 1\n")
                .await
                .unwrap();
        } else if line.starts_with("resize-window") {
            break;
        }
    }
    // While resize-window is in flight, claim_window rejects with Busy(Sizing).
    assert!(matches!(
        second.claim_window(WindowId(2)).await,
        Err(CoreError::Busy(BusyReason::Sizing))
    ));
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    pin.await.unwrap();

    // Release the pin, then re-claim passively so detach sends no `window-size latest`.
    let rel = {
        let second = Arc::clone(&second);
        tntmux_testkit::spawn(async move { second.size_window(WindowId(2), None, false).await })
    };
    assert_eq!(
        lines.next_line().await.unwrap().unwrap(),
        "set-window-option -t @2 window-size latest"
    );
    stdout_peer
        .write_all(b"%begin 1 0 1\n%end 1 0 1\n")
        .await
        .unwrap();
    assert!(
        lines
            .next_line()
            .await
            .unwrap()
            .unwrap()
            .starts_with("list-windows")
    );
    stdout_peer
        .write_all(format!("%begin 1 0 1\n{window}\n%end 1 0 1\n").as_bytes())
        .await
        .unwrap();
    rel.await.unwrap();
    second.claim_window(WindowId(2)).await.unwrap();
    first.detach();
    second.detach();
    let mut saw_detach = false;
    while let Some(line) = lines.next_line().await.unwrap() {
        assert!(
            !line.contains("window-size"),
            "passive claim must never write window-size: {line}"
        );
        if line == "detach-client" {
            saw_detach = true;
            break;
        }
    }
    assert!(saw_detach);
    control.force_abort();
}
