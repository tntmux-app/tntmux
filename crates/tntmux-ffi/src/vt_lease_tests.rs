use std::sync::{Arc, Mutex};

use tntmux_core::client::{
    CoreClient, PaneSnapshot as CorePaneSnapshot, SessionSnapshot as CoreSessionSnapshot,
    WindowSnapshot as CoreWindowSnapshot,
};
use tntmux_core::control::frame::{PaneId, SessionId, WindowId};
use tntmux_core::control::model::{
    CursorState as CoreCursorState, CursorStyle as CoreCursorStyle, MouseMode as CoreMouseMode,
    MouseTracking as CoreMouseTracking,
};
use tntmux_testkit::{Connect, ScriptedTransport, Step, gate, tmux};
use tntmux_vt::{CursorShape, MouseTrackingLevel, PromptMarkKind, VtTerminal};

use crate::vt_lease::{
    VT_CELL_STRIDE, VtLeaseStore, dispatch_vt_events, map_core_cursor_style,
    replay_initial_mouse_mode, vt_cell_stride,
};
use crate::{
    CloseReason, DesktopCoreConfig, HostConfig, PaneMetadata, StructureEvent, TntmuxCore,
    TntmuxError, VtCursorShape, VtEventListener, VtMouseTracking, VtPromptMarkKind,
};

#[derive(Default)]
struct RecordedVtEvents {
    dirty: Mutex<Vec<(u64, u64)>>,
    clipboard: Mutex<Vec<(u64, String)>>,
    bells: Mutex<Vec<u64>>,
    structures: Mutex<Vec<StructureEvent>>,
    structure_cv: std::sync::Condvar,
    metadata: Mutex<Vec<PaneMetadata>>,
    resyncs: Mutex<Vec<u64>>,
    closed: Mutex<Vec<CloseReason>>,
}

impl VtEventListener for RecordedVtEvents {
    fn on_pane_dirty(&self, pane_id: u64, generation: u64) {
        self.dirty.lock().unwrap().push((pane_id, generation));
    }
    fn on_clipboard_write(&self, pane_id: u64, text: String) {
        self.clipboard.lock().unwrap().push((pane_id, text));
    }
    fn on_bell(&self, pane_id: u64) {
        self.bells.lock().unwrap().push(pane_id);
    }
    fn on_structure(&self, _sequence: u64, event: StructureEvent, _previous_sequence: u64) {
        self.structures.lock().unwrap().push(event);
        self.structure_cv.notify_all();
    }
    fn on_pane_metadata(&self, _sequence: u64, metadata: PaneMetadata, _previous_sequence: u64) {
        self.metadata.lock().unwrap().push(metadata);
    }
    fn on_resync_required(&self, latest_sequence: u64) {
        self.resyncs.lock().unwrap().push(latest_sequence);
    }
    fn on_closed(&self, reason: CloseReason) {
        self.closed.lock().unwrap().push(reason);
    }
}

fn sample_snapshot(
    watermark: u64,
    pane_id: u64,
    seed_lines: &[&[u8]],
    deltas: &[u8],
) -> CoreSessionSnapshot {
    CoreSessionSnapshot {
        watermark,
        session_id: SessionId(1),
        session_name: b"main".to_vec(),
        identity: None,
        windows: vec![CoreWindowSnapshot {
            id: WindowId(1),
            name: b"work".to_vec(),
            active: true,
            width: 20,
            height: 4,
            layout_token: "tok".into(),
            dividers: Vec::new(),
            panes: vec![CorePaneSnapshot {
                id: PaneId(pane_id),
                x: 0,
                y: 0,
                width: 20,
                height: 4,
                paused: false,
                visible: true,
                seed_rows: seed_lines.iter().map(|s| s.to_vec()).collect(),
                deltas: deltas.to_vec(),
                mouse_mode: Some(CoreMouseMode {
                    tracking: CoreMouseTracking::Drag,
                    sgr: true,
                    utf8: false,
                }),
                title: b"shell".to_vec(),
                cursor: Some(CoreCursorState {
                    x: 2,
                    y: 1,
                    visible: true,
                    application_cursor: true,
                    application_keypad: false,
                    style: Some(CoreCursorStyle::SteadyBar),
                }),
                command: None,
                bracketed_paste: Some(true),
            }],
        }],
    }
}

fn decode_first_char(cells_packed: &[u8], col: usize) -> u32 {
    let off = col * VT_CELL_STRIDE;
    u32::from_le_bytes(cells_packed[off..off + 4].try_into().unwrap())
}

#[test]
fn vt_lease_store_handles_watermarks_coalescing_osc52_replay_and_queries() {
    assert_eq!(vt_cell_stride(), VT_CELL_STRIDE as u32);

    // Exhaustive enum & mode conversion checks.
    assert_eq!(
        VtCursorShape::from(CursorShape::Block),
        VtCursorShape::Block
    );
    assert_eq!(
        VtCursorShape::from(CursorShape::Underline),
        VtCursorShape::Underline
    );
    assert_eq!(VtCursorShape::from(CursorShape::Bar), VtCursorShape::Bar);
    assert_eq!(
        VtMouseTracking::from(MouseTrackingLevel::None),
        VtMouseTracking::None
    );
    assert_eq!(
        VtMouseTracking::from(MouseTrackingLevel::Click),
        VtMouseTracking::Click
    );
    assert_eq!(
        VtMouseTracking::from(MouseTrackingLevel::Drag),
        VtMouseTracking::Drag
    );
    assert_eq!(
        VtMouseTracking::from(MouseTrackingLevel::Move),
        VtMouseTracking::Move
    );
    assert_eq!(
        VtPromptMarkKind::from(PromptMarkKind::PromptStart),
        VtPromptMarkKind::PromptStart
    );
    assert_eq!(
        VtPromptMarkKind::from(PromptMarkKind::CommandStart),
        VtPromptMarkKind::CommandStart
    );
    assert_eq!(
        VtPromptMarkKind::from(PromptMarkKind::CommandExecuted),
        VtPromptMarkKind::CommandExecuted
    );
    assert_eq!(
        VtPromptMarkKind::from(PromptMarkKind::CommandFinished),
        VtPromptMarkKind::CommandFinished
    );
    assert_eq!(map_core_cursor_style(None), (CursorShape::Block, true));
    assert_eq!(
        map_core_cursor_style(Some(CoreCursorStyle::SteadyBlock)),
        (CursorShape::Block, false)
    );
    assert_eq!(
        map_core_cursor_style(Some(CoreCursorStyle::BlinkingUnderline)),
        (CursorShape::Underline, true)
    );
    assert_eq!(
        map_core_cursor_style(Some(CoreCursorStyle::SteadyUnderline)),
        (CursorShape::Underline, false)
    );
    assert_eq!(
        map_core_cursor_style(Some(CoreCursorStyle::BlinkingBar)),
        (CursorShape::Bar, true)
    );
    assert_eq!(
        map_core_cursor_style(Some(CoreCursorStyle::SteadyBar)),
        (CursorShape::Bar, false)
    );
    let mut mouse_vt = VtTerminal::new(2, 10).unwrap();
    for tracking in [
        CoreMouseTracking::Off,
        CoreMouseTracking::Press,
        CoreMouseTracking::Drag,
        CoreMouseTracking::Motion,
    ] {
        replay_initial_mouse_mode(
            &mut mouse_vt,
            &CoreMouseMode {
                tracking,
                sgr: true,
                utf8: false,
            },
        );
    }

    let store = VtLeaseStore::new();
    store.set_appearance(0xeeeeee, 0x101418, vec![0x000000, 0xcc0000], true);

    // Pre-snapshot deltas buffer until snapshot installation.
    let pre_old = store.apply_live_delta(7, 4, b"STALE");
    assert!(pre_old.dirty_generation.is_none());
    let pre_new = store.apply_live_delta(7, 6, b"LIVE");
    assert!(pre_new.dirty_generation.is_none());

    // Snapshot at watermark 5 suppresses complete AND cut OSC 52 in seed/deltas, drops seq 4,
    // and replays seq 6.
    let snap = sample_snapshot(
        5,
        7,
        &[b"hist0", b"row0", b"row1\x1b]52;c;c2VlZA==\x07"],
        b"\x07\x1b]52;c;cmVwbGF5\x07!\x1b]52;c;Y3V0",
    );
    let layout = store.install_snapshot(snap);
    assert_eq!(layout.watermark, 5);
    assert_eq!(layout.windows.len(), 1);
    assert_eq!(layout.windows[0].panes[0].id, 7);

    // A later live BEL terminating the cut OSC 52 from pane.deltas must NEVER emit clipboard data.
    let after_cut = store.apply_live_delta(7, 6, b"\x07");
    assert!(after_cut.clipboard_writes.is_empty());

    let first = store.take_pane_snapshot(7, false).expect("pane snapshot");
    assert!(first.full_redraw);
    assert_eq!(first.rows, 4);
    assert_eq!(first.cols, 20);
    assert_eq!(first.cursor.shape, VtCursorShape::Bar);
    assert!(!first.cursor.blink);
    assert_eq!(first.mouse_tracking, VtMouseTracking::Drag);
    assert_eq!(first.dirty_rows[0].cells_packed.len(), 20 * VT_CELL_STRIDE);
    assert_eq!(
        decode_first_char(&first.dirty_rows[0].cells_packed, 0),
        u32::from('h')
    );

    // Bracketed paste and DECCKM key encoding reflect seeded tmux state.
    assert_eq!(store.paste_boundary(7, true), b"\x1b[200~");
    assert_eq!(store.paste_boundary(7, false), b"\x1b[201~");
    assert_eq!(store.encode_key(7, 5, 0), b"\x1bOA");
    assert_eq!(store.encode_unichar(7, u32::from('c'), 4), b"\x03");
    assert!(store.encode_unichar(7, 0x11_0000, 0).is_empty());

    // Live delta <= watermark is ignored; multiple live deltas coalesce dirty notifications.
    assert!(
        store
            .apply_live_delta(7, 5, b"IGNORED")
            .dirty_generation
            .is_none()
    );
    let d1 = store.apply_live_delta(
        7,
        7,
        b"\r\n\x1b]133;A\x07\x1b]8;;https://example.org\x07link\x1b]8;;\x07\x07\x1b]52;c;bGl2ZQ==\x07",
    );
    assert!(d1.dirty_generation.is_some());
    assert!(d1.bell_rang);
    assert_eq!(d1.clipboard_writes, vec!["live"]);
    // Second delta before take_pane_snapshot coalesces (dirty_generation == None).
    let d2 = store.apply_live_delta(7, 8, b"\r\nmore\r\nlines\r\nscroll");
    assert!(d2.dirty_generation.is_none());

    let second = store.take_pane_snapshot(7, false).expect("second snapshot");
    assert!(!second.full_redraw);
    assert!(second.bell_count >= 1);
    assert!(second.scrollback_len >= 1);
    assert!(
        second
            .prompt_marks
            .iter()
            .all(|m| m.kind == VtPromptMarkKind::PromptStart)
    );

    let hist = store.scrollback_slice(7, 0, 4);
    assert!(!hist.is_empty());
    let extracted = store.extract_text(7, 0, 0, 0, 4);
    assert!(!extracted.is_empty());
    assert_eq!(store.visible_lines(7).len(), 4);

    // After take_pane_snapshot, dirty notification re-arms.
    let d3 = store.apply_live_delta(7, 9, b"again");
    assert!(d3.dirty_generation.is_some());

    // Missing pane queries return empty defaults cleanly.
    assert!(store.scrollback_slice(999, 0, 4).is_empty());
    assert!(store.extract_text(999, 0, 0, 0, 4).is_empty());
    assert!(store.visible_lines(999).is_empty());
    assert!(store.encode_key(999, 1, 0).is_empty());
    assert!(store.encode_unichar(999, u32::from('a'), 0).is_empty());
    assert!(store.paste_boundary(999, true).is_empty());

    // Resync and close clear internal state cleanly.
    store.on_resync(10);
    store.on_closed();
    assert!(store.take_pane_snapshot(7, false).is_none());
}

#[test]
fn pending_snapshot_buffers_interleaved_deltas_and_resync_rejects_stale_snapshots() {
    let store = VtLeaseStore::new();
    store.install_snapshot(sample_snapshot(10, 7, &[b"base"], b""));
    let _ = store.take_pane_snapshot(7, false).unwrap();

    // Start a post-initial snapshot (acquires pending guard) and interleave a live delta for a
    // brand-new sequence 12 while the snapshot reply (watermark 11) is in flight.
    let guard = store.begin_snapshot();
    let interleaved = store.apply_live_delta(7, 12, b"AFTER_SNAP");
    assert!(interleaved.dirty_generation.is_none());

    // Completing the snapshot at watermark 11 seeds "fresh" and then replays buffered seq 12.
    let _ = guard.complete(sample_snapshot(11, 7, &[b"fresh "], b""), None);
    let lines = store.visible_lines(7);
    assert!(lines.iter().any(|l| l.contains("AFTER_SNAP")), "{lines:?}");

    // Dropping a pending guard on RPC failure flushes buffered deltas cleanly.
    let failed_guard = store.begin_snapshot();
    let _ = store.apply_live_delta(7, 13, b" RECOVERED");
    drop(failed_guard);
    let lines = store.visible_lines(7);
    assert!(lines.concat().contains("RECOVERED"), "{lines:?}");

    // After on_resync(20), live deltas buffer and a stale snapshot (watermark 15 < 20) does NOT
    // clear the resync gate or overwrite panes; a recovery snapshot at watermark 20 does.
    store.on_resync(20);
    assert!(
        store
            .apply_live_delta(7, 21, b" POST_RESYNC")
            .dirty_generation
            .is_none()
    );
    let stale_guard = store.begin_snapshot();
    let _ = stale_guard.complete(sample_snapshot(15, 7, &[b"STALE_SEED"], b""), None);
    assert!(
        !store
            .visible_lines(7)
            .iter()
            .any(|l| l.contains("STALE_SEED"))
    );
    let good_guard = store.begin_snapshot();
    let _ = good_guard.complete(sample_snapshot(20, 7, &[b"GOOD"], b""), None);
    let recovered = store.visible_lines(7);
    assert!(
        recovered.iter().any(|l| l.contains("POST_RESYNC")),
        "{recovered:?}"
    );
}

#[test]
fn pre_snapshot_buffer_overflow_triggers_resync_and_recovers_with_racing_deltas() {
    let store = VtLeaseStore::new();
    let big = vec![b'x'; 2 * 1024 * 1024];
    assert!(store.apply_live_delta(7, 1, &big).overflow_resync.is_none());
    assert!(store.apply_live_delta(7, 2, &big).overflow_resync.is_none());
    let third = store.apply_live_delta(7, 3, &big);
    assert_eq!(third.overflow_resync, Some(3));
    // Subsequent deltas stay suppressed until recovery begins.
    assert!(store.apply_live_delta(7, 4, b"a").overflow_resync.is_none());

    // Begin recovery snapshot RPC; a live delta (seq 6) arriving before complete(watermark 5)
    // must buffer rather than bumping resync_min_watermark past 5 and wedging recovery.
    let guard = store.begin_snapshot();
    assert!(
        store
            .apply_live_delta(7, 6, b"AFTER_RECOVERY")
            .dirty_generation
            .is_none()
    );
    let _ = guard.complete(sample_snapshot(5, 7, &[b"recovered "], b""), None);
    let _ = store.take_pane_snapshot(7, false).expect("pane snapshot");
    let lines = store.visible_lines(7);
    assert!(
        lines.concat().contains("AFTER_RECOVERY"),
        "missing racing post-recovery delta: {lines:?}"
    );

    // Subsequent live delta resumes normal dirty delivery without wedging.
    let live = store.apply_live_delta(7, 7, b"!");
    assert!(live.dirty_generation.is_some());
}

#[tokio::test]
async fn scripted_client_proves_per_lease_vt_isolation_and_delivery() {
    let host = tmux::host("scripted");
    let (pause_emit, release_emit) = gate();
    let (pause_end, release_end) = gate();

    let mut steps = tmux::seed(42, "initial line");
    steps.push(Step::Pause(pause_emit));
    // Octal escapes for BEL (\007) and ESC (\033) in tmux %output framing plus metadata & rename.
    steps.push(Step::Send(
        b"%output %0 HELLO\\007\\033]52;c;b2s=\\007\n%window-renamed @0 editor\n%subscription-changed tntmux-ptitle $0 @0 0 %0 : my-title\n"
            .to_vec(),
    ));
    steps.push(Step::Pause(pause_end));
    steps.push(Step::Expect("detach-client".into()));
    steps.push(Step::Send(b"%exit\n".to_vec()));
    steps.push(Step::Eof);

    let transport = ScriptedTransport::new(vec![Connect {
        host: host.clone(),
        result: Ok(vec![
            tmux::version("tmux 3.6"),
            tmux::listing(None, 42),
            tmux::attach(None, steps, Some(0)),
            tmux::listing(None, 42),
        ]),
    }]);
    let client = CoreClient::new(transport.clone());

    let (lease_one, rx_one) = client
        .open_session(host.clone(), "$0", None, None)
        .await
        .expect("open first lease");
    let (lease_two, rx_two) = client
        .open_session(host, "$0", None, None)
        .await
        .expect("open second lease");

    let store_one = VtLeaseStore::new();
    let store_two = VtLeaseStore::new();
    let rec_one = Arc::new(RecordedVtEvents::default());
    let rec_two = Arc::new(RecordedVtEvents::default());

    let task_one = tntmux_testkit::spawn(dispatch_vt_events(
        rx_one,
        Arc::clone(&store_one),
        rec_one.clone(),
    ));
    let task_two = tntmux_testkit::spawn(dispatch_vt_events(
        rx_two,
        Arc::clone(&store_two),
        rec_two.clone(),
    ));

    let snap_one = lease_one.snapshot().await.expect("snap one");
    let snap_two = lease_two.snapshot().await.expect("snap two");
    store_one.install_snapshot(snap_one);
    store_two.install_snapshot(snap_two);
    let _ = store_one.take_pane_snapshot(0, true).unwrap();
    let _ = store_two.take_pane_snapshot(0, true).unwrap();

    // Release live %output, %window-renamed, and metadata subscription update.
    release_emit.release();

    tokio::time::timeout(std::time::Duration::from_secs(2), async {
        loop {
            if !rec_one.dirty.lock().unwrap().is_empty()
                && !rec_two.dirty.lock().unwrap().is_empty()
                && !rec_one.structures.lock().unwrap().is_empty()
                && !rec_one.metadata.lock().unwrap().is_empty()
            {
                break;
            }
            tokio::time::sleep(std::time::Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("both leases receive dirty signal, structure, and metadata events");

    // Reading lease one's snapshot does not clear lease two's dirty rows.
    let s1 = store_one.take_pane_snapshot(0, false).unwrap();
    assert!(!s1.dirty_rows.is_empty());
    let s2 = store_two.take_pane_snapshot(0, false).unwrap();
    assert!(!s2.dirty_rows.is_empty());
    assert_eq!(*rec_one.clipboard.lock().unwrap(), vec![(0, "ok".into())]);
    assert_eq!(*rec_two.clipboard.lock().unwrap(), vec![(0, "ok".into())]);
    assert_eq!(*rec_one.bells.lock().unwrap(), vec![0]);

    // Detaching lease one closes only lease one; lease two stays live.
    lease_one.detach();
    task_one.await;
    assert_eq!(*rec_one.closed.lock().unwrap(), vec![CloseReason::Detached]);
    assert!(rec_two.closed.lock().unwrap().is_empty());

    release_end.release();
    lease_two.detach();
    task_two.await;
    assert_eq!(*rec_two.closed.lock().unwrap(), vec![CloseReason::Detached]);
    transport.finish().await;
}

#[test]
fn session_handle_desktop_methods_drive_vt_store_end_to_end() {
    let host = tmux::host("scripted-handle");
    let (pause_end, release_end) = gate();

    let mut steps = tmux::seed(99, "hello world");
    // Hide output window (pause %0 + no-output + pause subscriptions), then re-show @0.
    tmux::answer(&mut steps, "refresh-client -A '%0:pause'", "");
    tmux::answer(&mut steps, "refresh-client -f no-output", "");
    tmux::answer(&mut steps, "refresh-client -B tntmux-ptitle", "");
    tmux::answer(&mut steps, "refresh-client -B tntmux-pcmd", "");
    tmux::answer_prefix(
        &mut steps,
        "list-windows -F ",
        &tmux::window_row(0, 0, true, 0, (80, 24), "main"),
    );
    tmux::answer_prefix(&mut steps, "list-panes -s -F ", "%0\t@0\t0 bash\tshell");
    tmux::answer(&mut steps, "refresh-client -f !no-output", "");
    tmux::answer_prefix(&mut steps, "refresh-client -B 'tntmux-ptitle:", "");
    tmux::answer_prefix(&mut steps, "refresh-client -B 'tntmux-pcmd:", "");
    tmux::answer(&mut steps, "refresh-client -A '%0:continue'", "");
    steps.push(Step::ExpectPrefix("display-message -p -t %0 ".into()));
    let mut recap = tmux::reply(tmux::NORMAL_MODES);
    recap.extend(tmux::reply("window zero"));
    steps.push(Step::Send(recap));
    // Pause pane %0 via flow control and exercise refresh_vt_paused_pane.
    steps.push(Step::Send(b"%pause %0\n".to_vec()));
    steps.push(Step::ExpectPrefix("display-message -p -t %0 ".into()));
    let mut paused_cap = tmux::reply(tmux::NORMAL_MODES);
    paused_cap.extend(tmux::reply("paused capture"));
    steps.push(Step::Send(paused_cap));
    steps.push(Step::Pause(pause_end));
    steps.push(Step::Expect("detach-client".into()));
    steps.push(Step::Send(b"%exit\n".to_vec()));
    steps.push(Step::Eof);

    let transport = ScriptedTransport::new(vec![Connect {
        host: host.clone(),
        result: Ok(vec![
            tmux::version("tmux 3.6"),
            tmux::listing(None, 99),
            tmux::attach(None, steps, Some(0)),
        ]),
    }]);
    let client = CoreClient::new(transport.clone());
    let runtime = crate::runtime::RuntimeOwner::new().expect("runtime");
    let (lease, receiver) = runtime
        .block_on(client.open_session(host, "$0", None, None))
        .unwrap()
        .expect("open lease");
    let store = VtLeaseStore::new();
    let recorded = Arc::new(RecordedVtEvents::default());
    let task = runtime
        .spawn(dispatch_vt_events(
            receiver,
            Arc::clone(&store),
            recorded.clone(),
        ))
        .unwrap();
    let handle = crate::SessionHandle {
        runtime: Arc::clone(&runtime),
        lease: Arc::new(lease),
        vt: Some(store),
    };

    handle.set_vt_appearance(0xffffff, 0x000000, vec![0x111111], true);
    let layout = handle.vt_snapshot().expect("vt_snapshot");
    assert_eq!(layout.windows.len(), 1);
    assert_eq!(handle.pane_visible_lines(0)[0], "hello world");
    assert_eq!(handle.pane_extract_text(0, 0, 0, 0, 4), "hello");
    assert!(handle.pane_scrollback_slice(0, 0, 4).is_empty());
    assert_eq!(handle.pane_encode_key(0, 1, 0), b"\r");
    assert_eq!(handle.pane_encode_unichar(0, u32::from('a'), 0), b"a");
    assert!(handle.pane_paste_boundary(0, true).is_empty());
    let snap = handle.take_pane_snapshot(0, true).expect("pane snap");
    assert!(snap.full_redraw);

    let hidden = handle
        .set_vt_output_window(None)
        .expect("hide output window");
    assert_eq!(hidden.windows.len(), 1);
    let selected = handle
        .set_vt_output_window(Some(0))
        .expect("set_vt_output_window");
    assert_eq!(selected.windows[0].id, 0);
    assert_eq!(handle.pane_visible_lines(0)[0], "window zero");

    // Wait for %pause %0 structure event via condvar, then refresh paused pane.
    let (guard, timeout) = recorded
        .structure_cv
        .wait_timeout_while(
            recorded.structures.lock().unwrap(),
            std::time::Duration::from_secs(2),
            |events| events.is_empty(),
        )
        .unwrap();
    assert!(!timeout.timed_out() && !guard.is_empty());
    drop(guard);
    let paused = handle
        .refresh_vt_paused_pane(0)
        .expect("refresh_vt_paused_pane");
    assert_eq!(paused.windows.len(), 1);
    assert_eq!(handle.pane_visible_lines(0)[0], "paused capture");

    // open_vt_session error path on unreachable loopback port exercises TntmuxCore::open_vt_session.
    let listener = std::net::TcpListener::bind((std::net::Ipv4Addr::LOCALHOST, 0)).unwrap();
    let unused_port = listener.local_addr().unwrap().port();
    drop(listener);
    let core = TntmuxCore::new_desktop(DesktopCoreConfig::default()).unwrap();
    let result = core.open_vt_session(
        HostConfig {
            name: "127.0.0.1".into(),
            port: Some(unused_port),
            user: Some("tntmux".into()),
            ..HostConfig::default()
        },
        "$0".into(),
        String::new(),
        None,
        Arc::new(RecordedVtEvents::default()),
    );
    assert!(matches!(result, Err(TntmuxError::Connect { .. })));
    core.shutdown();

    release_end.release();
    handle.detach();
    let _ = runtime.block_on(task);
    let _ = runtime.block_on(transport.finish());
    if let Some(rt) = runtime.take() {
        rt.shutdown_background();
    }
}
