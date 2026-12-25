//! The FFI's Rust-side lifecycle proof against the sshd/tmux harness.

use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use tntmux_ffi::{
    CloseReason, CoreConfig, CredentialFailure, CredentialSource, EventListener, HostConfig,
    KeyHolding, PaneMetadata, RejectionReason, RetryClass, SavedKey, SessionHandle,
    SessionIdentity, StructureEvent, StructureKind, TntmuxCore, TntmuxError, WindowGrid,
    WindowSnapshot,
};

#[derive(Default)]
struct Recorded {
    deltas: Vec<(u64, u64, Vec<u8>)>,
    structures: Vec<(u64, StructureEvent)>,
    subscriptions: Vec<(u64, PaneMetadata)>,
    resyncs: Vec<u64>,
    closed: Vec<CloseReason>,
    /// (sequence, previous sequence) of every event, in arrival order.
    chain: Vec<(u64, u64)>,
}

impl Recorded {
    /// An unfiltered listener without resyncs gets every event, each naming
    /// the one before it.
    fn assert_chained(&self) {
        assert!(self.resyncs.is_empty());
        for pair in self.chain.windows(2) {
            assert_eq!(pair[1].1, pair[0].0, "chain {:?}", self.chain);
        }
        assert_eq!(self.chain.first().map(|(_, previous)| *previous), Some(0));
    }
}

#[derive(Default)]
struct Recorder {
    state: Mutex<Recorded>,
    changed: Condvar,
    panic_on_first_delta: bool,
    panicked: AtomicBool,
}

impl EventListener for Recorder {
    fn on_pane_delta(&self, pane_id: u64, sequence: u64, bytes: Vec<u8>, previous_sequence: u64) {
        if self.panic_on_first_delta && !self.panicked.swap(true, Ordering::SeqCst) {
            // Synchronize with wait_for's condition check so this notification
            // cannot be lost between its predicate and condvar wait.
            let guard = self.state.lock().unwrap();
            self.changed.notify_all();
            drop(guard);
            panic!("deliberate listener panic");
        }
        let mut state = self.state.lock().unwrap();
        state.deltas.push((pane_id, sequence, bytes));
        state.chain.push((sequence, previous_sequence));
        drop(state);
        self.changed.notify_all();
    }

    fn on_structure(&self, sequence: u64, event: StructureEvent, previous_sequence: u64) {
        let mut state = self.state.lock().unwrap();
        state.structures.push((sequence, event));
        state.chain.push((sequence, previous_sequence));
        drop(state);
        self.changed.notify_all();
    }

    fn on_pane_metadata(&self, sequence: u64, metadata: PaneMetadata, previous_sequence: u64) {
        let mut state = self.state.lock().unwrap();
        state.subscriptions.push((sequence, metadata));
        state.chain.push((sequence, previous_sequence));
        drop(state);
        self.changed.notify_all();
    }

    fn on_resync_required(&self, latest_sequence: u64) {
        self.state.lock().unwrap().resyncs.push(latest_sequence);
        self.changed.notify_all();
    }

    fn on_closed(&self, reason: CloseReason) {
        self.state.lock().unwrap().closed.push(reason);
        self.changed.notify_all();
    }
}

impl Recorder {
    fn wait_for(&self, description: &str, predicate: impl Fn(&Recorded) -> bool) {
        let deadline = Instant::now() + Duration::from_secs(30);
        let mut state = self.state.lock().unwrap();
        while !predicate(&state) {
            let remaining = deadline
                .checked_duration_since(Instant::now())
                .unwrap_or_default();
            assert!(!remaining.is_zero(), "timed out waiting for {description}");
            let (next, timeout) = self.changed.wait_timeout(state, remaining).unwrap();
            state = next;
            assert!(
                !timeout.timed_out() || predicate(&state),
                "timed out waiting for {description}"
            );
        }
    }
}

/// The harness as an SSH-key host: its own key is the app's `"harness"`.
fn host_for(sshd: &tntmux_harness::Sshd) -> HostConfig {
    HostConfig {
        name: "127.0.0.1".into(),
        port: Some(sshd.port()),
        user: Some(tntmux_harness::USER.into()),
        key_id: Some("harness".into()),
        allow_device_key: false,
        password_id: None,
    }
}

/// The app's credentials, holding the unencrypted OpenSSH key at this path
/// as `"harness"`, sealed: the core unseals it to sign.
struct HarnessKey(std::path::PathBuf);

impl CredentialSource for HarnessKey {
    fn password(&self, _password_id: String) -> Result<Option<String>, CredentialFailure> {
        Ok(None)
    }

    fn key(&self, key_id: String) -> Result<Option<SavedKey>, CredentialFailure> {
        assert_eq!(key_id, "harness");
        let mut public = self.0.clone().into_os_string();
        public.push(".pub");
        Ok(Some(SavedKey {
            public_key: std::fs::read_to_string(public).expect("public key"),
            holding: KeyHolding::Sealed,
        }))
    }

    fn sign(
        &self,
        _key_id: String,
        _alg: String,
        _data: Vec<u8>,
    ) -> Result<Vec<u8>, CredentialFailure> {
        unreachable!("a sealed key is unsealed, never signed by the source")
    }

    fn unseal(&self, key_id: String) -> Result<Vec<u8>, CredentialFailure> {
        assert_eq!(key_id, "harness");
        Ok(std::fs::read(&self.0).expect("private key"))
    }
}

fn core_for(sshd: &tntmux_harness::Sshd) -> Arc<TntmuxCore> {
    core_with_key(sshd, sshd.key_path())
}

/// A core whose credentials hold the key at `key` as the harness host's own.
fn core_with_key(sshd: &tntmux_harness::Sshd, key: std::path::PathBuf) -> Arc<TntmuxCore> {
    let core = TntmuxCore::new(CoreConfig {
        known_hosts_files: vec![sshd.dir().join("known_hosts").display().to_string()],
        host_pins_file: None,
    })
    .expect("core");
    core.set_credential_source(Arc::new(HarnessKey(key)));
    core
}

fn tmux(core: &TntmuxCore, host: &HostConfig, args: &[&str]) {
    tmux_output(core, host, args);
}

/// A tmux command's output, which must succeed.
fn tmux_output(core: &TntmuxCore, host: &HostConfig, args: &[&str]) -> String {
    let mut argv = vec!["tmux".to_string(), "-u".to_string()];
    argv.extend(args.iter().map(|arg| (*arg).to_string()));
    let output = core.exec(host.clone(), argv).expect("tmux exec");
    assert_eq!(
        output.exit_code,
        Some(0),
        "tmux failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8_lossy(&output.stdout)
        .trim_end()
        .to_string()
}

/// `probe`'s first value, polled for at most 30 s.
fn eventually<T>(description: &str, probe: impl FnMut() -> Option<T>) -> T {
    tntmux_testkit::live::eventually(description, Duration::from_secs(30), probe)
}

/// One window of the lease's current snapshot.
fn window_of(handle: &SessionHandle, window_id: u64) -> WindowSnapshot {
    handle
        .snapshot()
        .expect("snapshot")
        .windows
        .into_iter()
        .find(|window| window.id == window_id)
        .expect("the window")
}

/// The lease's window once `want` holds for it.
fn window_where(
    handle: &SessionHandle,
    window_id: u64,
    description: &str,
    want: impl Fn(&WindowSnapshot) -> bool,
) -> WindowSnapshot {
    eventually(description, || {
        Some(window_of(handle, window_id)).filter(|window| want(window))
    })
}

#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn full_shared_session_lifecycle() {
    tntmux_harness::require();
    let sshd = tntmux_harness::Sshd::start("3.6").expect("harness sshd");
    let host = host_for(&sshd);
    let core = core_for(&sshd);

    tmux(
        &core,
        &host,
        &[
            "-L",
            "ffi",
            "new-session",
            "-d",
            "-s",
            "shared",
            "printf 'SEED_FFI\\n'; exec sh",
        ],
    );
    tmux(
        &core,
        &host,
        &["-L", "ffi", "new-session", "-d", "-s", "other"],
    );

    let sessions = core
        .list_sessions(host.clone(), "ffi".into())
        .expect("list sessions");
    assert!(sessions.iter().any(|session| session.name == "shared"));
    assert!(sessions.iter().any(|session| session.name == "other"));

    let missing = core.open_session(
        host.clone(),
        "missing".into(),
        "ffi".into(),
        None,
        Arc::new(Recorder::default()),
        0,
    );
    assert!(matches!(missing, Err(TntmuxError::SessionNotFound { .. })));
    // An identity the session no longer has (a stale saved tile) is refused as a changed target.
    let shared = sessions.iter().find(|session| session.name == "shared");
    let stale = SessionIdentity {
        session_created: shared.unwrap().identity.session_created + 1,
        ..shared.unwrap().identity.clone()
    };
    let changed = core.open_session(
        host.clone(),
        "shared".into(),
        "ffi".into(),
        Some(stale),
        Arc::new(Recorder::default()),
        0,
    );
    assert!(matches!(changed, Err(TntmuxError::TargetChanged { .. })));

    let first_listener = Arc::new(Recorder::default());
    let first = core
        .open_session(
            host.clone(),
            "shared".into(),
            "ffi".into(),
            None,
            first_listener.clone(),
            0,
        )
        .expect("first shared handle");
    let snapshot = first.snapshot().expect("atomic snapshot");
    let pane = snapshot.windows[0].panes[0].id;
    let seed: Vec<u8> = snapshot.windows[0].panes[0]
        .seed_rows
        .iter()
        .flat_map(|row| row.iter().copied())
        .chain(snapshot.windows[0].panes[0].deltas.iter().copied())
        .collect();
    assert!(String::from_utf8_lossy(&seed).contains("SEED_FFI"));

    // A second listener shares the same core session actor/control client.
    let second_listener = Arc::new(Recorder::default());
    let second = core
        .open_session(
            host.clone(),
            "shared".into(),
            "ffi".into(),
            None,
            second_listener.clone(),
            0,
        )
        .expect("second shared handle");
    let second_snapshot = second.snapshot().expect("second snapshot");
    assert_eq!(snapshot.session_id, second_snapshot.session_id);
    let clients = core
        .exec(
            host.clone(),
            [
                "tmux",
                "-u",
                "-L",
                "ffi",
                "list-clients",
                "-t",
                "shared",
                "-F",
                "#{client_control_mode}",
            ]
            .map(str::to_string)
            .to_vec(),
        )
        .expect("list clients");
    assert_eq!(clients.exit_code, Some(0));
    assert_eq!(
        String::from_utf8_lossy(&clients.stdout)
            .lines()
            .collect::<Vec<_>>(),
        ["1"]
    );

    // The lease sizes its window; tmux confirms the grid.
    let grid = first
        .size_window(
            snapshot.windows[0].id,
            Some(WindowGrid {
                columns: 100,
                rows: 40,
            }),
            true,
        )
        .expect("size window");
    assert_eq!((grid.columns, grid.rows), (100, 40));
    first.enable_flow_control(1).expect("flow control");
    first
        .send_bytes(pane, b"printf 'SHARED_FFI_%d\\n' 42\n".to_vec(), 0)
        .expect("send bytes");
    first_listener.wait_for("first listener delta", |state| {
        state.deltas.iter().any(|(_, sequence, bytes)| {
            *sequence > snapshot.watermark && String::from_utf8_lossy(bytes).contains("SHARED_FFI")
        })
    });
    first_listener.state.lock().unwrap().assert_chained();
    second_listener.wait_for("second listener fanout", |state| {
        state.deltas.iter().any(|(_, sequence, bytes)| {
            *sequence > second_snapshot.watermark
                && String::from_utf8_lossy(bytes).contains("SHARED_FFI")
        })
    });

    // Keys with an Enter gap (docs/program-plugins.md, "Where it plugs in"): the CR after the text waits 50 ms on the
    // server, and the shell still runs the line.
    first
        .send_bytes(pane, b"printf 'GAP_FFI_%d\\n' 50\r".to_vec(), 50)
        .expect("send bytes");
    first_listener.wait_for("the Enter-gap line's output", |state| {
        state
            .deltas
            .iter()
            .any(|(_, _, bytes)| String::from_utf8_lossy(bytes).contains("GAP_FFI_50"))
    });

    first
        .send_paste(pane, b"printf 'PASTE_FFI\\n'\n".to_vec(), false)
        .expect("paste");
    tmux(
        &core,
        &host,
        &[
            "-L",
            "ffi",
            "new-window",
            "-d",
            "-t",
            "shared",
            "-n",
            "extra",
        ],
    );
    first_listener.wait_for("typed window add", |state| {
        state
            .structures
            .iter()
            .any(|(_, event)| event.kind == StructureKind::WindowAdd && event.window_id.is_some())
    });

    // Releasing one lease closes only its listener; the shared actor lives.
    first.detach();
    first_listener.wait_for("first detached", |state| {
        state.closed == vec![CloseReason::Detached]
    });
    assert!(matches!(
        first.send_bytes(pane, b"late\n".to_vec(), 0),
        Err(TntmuxError::Closed { .. })
    ));
    second
        .send_bytes(pane, b"printf 'STILL_SHARED\\n'\n".to_vec(), 0)
        .expect("second handle remains live");
    second_listener.wait_for("second remains live", |state| {
        state
            .deltas
            .iter()
            .any(|(_, _, bytes)| String::from_utf8_lossy(bytes).contains("STILL_SHARED"))
    });

    // The last lease's handle deliberately stays alive while a new open races
    // the old actor's detach drain. This must start a fresh actor, not surface
    // a transient Closed from the old command channel.
    second.detach();
    let reopened_listener = Arc::new(Recorder::default());
    let reopened = core
        .open_session(
            host.clone(),
            format!("${}", snapshot.session_id),
            "ffi".into(),
            None,
            reopened_listener.clone(),
            0,
        )
        .expect("reopen immediately after last detach");
    second_listener.wait_for("second detached", |state| {
        state.closed == vec![CloseReason::Detached]
    });
    let reopened_snapshot = reopened.snapshot().expect("reopened snapshot");
    assert_eq!(reopened_snapshot.session_id, snapshot.session_id);
    reopened
        .send_bytes(pane, b"printf 'REOPENED_FFI\n'\n".to_vec(), 0)
        .expect("reopened handle is live");
    reopened_listener.wait_for("reopened listener delta", |state| {
        state.deltas.iter().any(|(_, sequence, bytes)| {
            *sequence > reopened_snapshot.watermark
                && String::from_utf8_lossy(bytes).contains("REOPENED_FFI")
        })
    });

    core.suspend().expect("suspend live core");
    reopened_listener.wait_for("suspend closes reopened listener", |state| {
        state.closed == vec![CloseReason::Detached]
    });
    assert!(matches!(
        reopened.snapshot(),
        Err(TntmuxError::Closed { .. })
    ));
    core.suspend().expect("repeat suspend is idempotent");
    let resumed_listener = Arc::new(Recorder::default());
    let resumed = core
        .open_session(
            host.clone(),
            format!("${}", snapshot.session_id),
            "ffi".into(),
            None,
            resumed_listener.clone(),
            0,
        )
        .expect("core remains reusable after suspend");
    assert!(
        String::from_utf8_lossy(
            &resumed.snapshot().expect("fresh resumed snapshot").windows[0].panes[0]
                .seed_rows
                .concat()
        )
        .contains("SEED_FFI")
    );
    resumed.detach();
    resumed_listener.wait_for("resumed detached", |state| {
        state.closed == vec![CloseReason::Detached]
    });
    core.shutdown();
    core.shutdown();
    assert!(matches!(core.suspend(), Err(TntmuxError::Closed { .. })));
    assert!(matches!(
        core.list_sessions(host, "ffi".into()),
        Err(TntmuxError::Closed { .. })
    ));
}

#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn listener_exception_is_contained() {
    tntmux_harness::require();
    let sshd = tntmux_harness::Sshd::start("3.6").expect("harness sshd");
    let host = host_for(&sshd);
    let core = core_for(&sshd);
    tmux(
        &core,
        &host,
        &["-L", "panic", "new-session", "-d", "-s", "panic"],
    );
    let listener = Arc::new(Recorder {
        panic_on_first_delta: true,
        ..Recorder::default()
    });
    let handle = core
        .open_session(
            host,
            "panic".into(),
            "panic".into(),
            None,
            listener.clone(),
            0,
        )
        .expect("open");
    let pane = handle.snapshot().unwrap().windows[0].panes[0].id;
    handle
        .send_bytes(pane, b"printf 'FIRST\\n'\n".to_vec(), 0)
        .unwrap();
    listener.wait_for("listener panic", |_| {
        listener.panicked.load(Ordering::SeqCst)
    });
    handle
        .send_bytes(pane, b"printf 'AFTER_PANIC\\n'\n".to_vec(), 0)
        .unwrap();
    listener.wait_for("delivery after panic", |state| {
        state
            .deltas
            .iter()
            .any(|(_, _, bytes)| String::from_utf8_lossy(bytes).contains("AFTER_PANIC"))
    });
    handle.detach();
    listener.wait_for("closed", |state| !state.closed.is_empty());
    core.shutdown();
}

#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn wrong_identity_is_typed_auth() {
    tntmux_harness::require();
    let sshd = tntmux_harness::Sshd::start("3.6").expect("harness sshd");
    let bogus = sshd.dir().join("bogus_key");
    let output = Command::new("ssh-keygen")
        .args(["-q", "-t", "ed25519", "-N", ""])
        .arg("-f")
        .arg(&bogus)
        .output()
        .expect("ssh-keygen");
    assert!(output.status.success());
    // The host's own key, which the server doesn't know.
    let core = core_with_key(&sshd, bogus);
    assert!(matches!(
        core.list_sessions(host_for(&sshd), "missing".into()),
        Err(TntmuxError::Auth { .. })
    ));
    core.shutdown();
}

#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn workspace_management_crosses_the_ffi() {
    tntmux_harness::require();
    let sshd = tntmux_harness::Sshd::start("3.6").expect("harness sshd");
    let host = host_for(&sshd);
    let core = core_for(&sshd);
    tmux(
        &core,
        &host,
        &[
            "-L",
            "mgmt",
            "new-session",
            "-d",
            "-s",
            "mgmt",
            "-x",
            "90",
            "-y",
            "25",
        ],
    );
    let listed = || {
        core.list_session_windows(host.clone(), "mgmt".into())
            .expect("list session windows")
    };
    let first = listed();
    assert_eq!(first.len(), 1);
    let session = first[0].session.clone();
    assert_eq!((session.name.as_str(), first[0].windows.len()), ("mgmt", 1));
    let main = first[0].windows[0].id;

    // A new session, and a named window in this session's generation: each lists as created.
    let second = core
        .new_session(host.clone(), "mgmt".into(), "second".into())
        .expect("new session");
    let extra = core
        .new_window(
            host.clone(),
            "mgmt".into(),
            session.id,
            session.identity.clone(),
            Some("extra".into()),
        )
        .expect("new window");
    assert_eq!(extra.session_id, session.id);
    let created = listed();
    let mgmt = created.iter().find(|s| s.session.id == session.id).unwrap();
    assert!(
        mgmt.windows
            .iter()
            .any(|window| window.id == extra.window_id
                && window.index == extra.window_index
                && window.name == "extra")
    );
    let other = created
        .iter()
        .find(|s| s.session.id == second.session_id)
        .unwrap();
    assert_eq!(other.session.name, "second");
    assert_eq!(
        other
            .windows
            .iter()
            .map(|window| window.id)
            .collect::<Vec<_>>(),
        [second.window_id]
    );

    let listener = Arc::new(Recorder::default());
    let handle = core
        .open_session(
            host.clone(),
            format!("${}", session.id),
            "mgmt".into(),
            Some(session.identity.clone()),
            listener.clone(),
            0,
        )
        .expect("open");
    let grid = |columns, rows| Some(WindowGrid { columns, rows });
    handle
        .size_window(main, grid(90, 25), true)
        .expect("hold the main window");
    // A window the lease doesn't hold isn't its to edit.
    assert!(matches!(
        handle.rename_window(extra.window_id, "not held".into()),
        Err(TntmuxError::Rejected {
            reason: RejectionReason::NotWindowOwner,
            retry: RetryClass::Fatal,
            detail: None
        })
    ));

    // Other clients' sizes: none while only the lease's control client is attached, which never drives them; a
    // terminal attached from a second tmux server reports its area less its status line; another server is a change.
    let sizes = || {
        core.list_client_sizes(host.clone(), "mgmt".into(), session.identity.clone())
            .expect("client sizes")
    };
    assert!(sizes().is_empty());
    tmux(
        &core,
        &host,
        &[
            "-L",
            "outer",
            "new-session",
            "-d",
            "-x",
            "100",
            "-y",
            "30",
            "env -u TMUX TERM=xterm-256color tmux -u -L mgmt attach -t mgmt",
        ],
    );
    let area = tmux_output(
        &core,
        &host,
        &[
            "-L",
            "outer",
            "display-message",
            "-p",
            "#{pane_width} #{pane_height}",
        ],
    );
    let (columns, rows) = area.split_once(' ').unwrap();
    let (columns, rows): (u32, u32) = (columns.parse().unwrap(), rows.parse().unwrap());
    let attached = eventually("the terminal's size", || {
        Some(sizes()).filter(|s| !s.is_empty())
    });
    assert_eq!(
        attached
            .iter()
            .map(|size| (size.columns, size.rows))
            .collect::<Vec<_>>(),
        [(columns, rows - 1)]
    );
    let replaced = SessionIdentity {
        server_pid: session.identity.server_pid + 1,
        ..session.identity.clone()
    };
    assert!(matches!(
        core.list_client_sizes(host.clone(), "mgmt".into(), replaced),
        Err(TntmuxError::TargetChanged { .. })
    ));
    tmux(&core, &host, &["-L", "outer", "kill-server"]);

    // Pane edits on the held window, each read back from the lease's snapshot.
    let before = window_of(&handle, main);
    let target = before.panes[0].id;
    handle
        .split_pane(main, before.layout_token.clone(), target, true)
        .expect("split");
    let split = window_where(&handle, main, "the split", |window| window.panes.len() == 2);
    assert!(split.panes.iter().all(|pane| pane.y == 0), "side by side");
    assert_ne!(split.panes[0].x, split.panes[1].x);
    assert_eq!(split.dividers.len(), 1);
    let left = split.panes.iter().find(|pane| pane.x == 0).unwrap().clone();
    handle
        .resize_divider(main, split.layout_token.clone(), split.dividers[0].id, 3)
        .expect("resize divider");
    let resized = window_where(&handle, main, "the divider's move", |window| {
        window
            .panes
            .iter()
            .any(|pane| pane.id == left.id && pane.width == left.width + 3)
    });
    assert_eq!((resized.width, resized.height), (90, 25));
    let (a, b) = (resized.panes[0].clone(), resized.panes[1].clone());
    handle
        .swap_panes(main, resized.layout_token.clone(), a.id, b.id)
        .expect("swap");
    let swapped = window_where(&handle, main, "the swap", |window| {
        window
            .panes
            .iter()
            .any(|pane| pane.id == a.id && (pane.x, pane.width) == (b.x, b.width))
    });
    let moved = swapped.panes.iter().find(|pane| pane.id == b.id).unwrap();
    assert_eq!(
        (moved.x, moved.y, moved.width, moved.height),
        (a.x, a.y, a.width, a.height)
    );
    handle
        .zoom_pane(main, swapped.layout_token.clone(), target)
        .expect("zoom");
    let zoomed = window_where(&handle, main, "the zoom", |window| {
        window.panes.iter().filter(|pane| pane.visible).count() == 1
    });
    assert!(
        zoomed
            .panes
            .iter()
            .any(|pane| pane.id == target && pane.visible)
    );
    handle
        .zoom_pane(main, zoomed.layout_token.clone(), target)
        .expect("unzoom");
    window_where(&handle, main, "the unzoom", |window| {
        window.panes.iter().all(|pane| pane.visible)
    });

    // Output: a hidden tile gets none of its panes' bytes, and showing the window again recaptures what it missed;
    // after a skip, the next snapshot recaptures the screen and resumes the pane.
    let pane = format!("%{target}");
    let shows = |marker: &str| {
        let capture = || {
            tmux_output(
                &core,
                &host,
                &["-L", "mgmt", "capture-pane", "-p", "-t", &pane],
            )
        };
        eventually(marker, || capture().contains(marker).then_some(()));
    };
    let seeded = |snapshot: tntmux_ffi::SessionSnapshot| {
        let window = snapshot
            .windows
            .into_iter()
            .find(|window| window.id == main)
            .unwrap();
        let seeded = window.panes.into_iter().find(|p| p.id == target).unwrap();
        assert!(!seeded.paused);
        String::from_utf8_lossy(&seeded.seed_rows.concat()).into_owned()
    };
    handle.set_output_window(None).expect("hide output");
    tmux(
        &core,
        &host,
        &[
            "-L",
            "mgmt",
            "send-keys",
            "-t",
            &pane,
            "printf 'HIDDEN_%s\\n' MGMT",
            "Enter",
        ],
    );
    shows("HIDDEN_MGMT");
    assert!(
        !listener
            .state
            .lock()
            .unwrap()
            .deltas
            .iter()
            .any(|(_, _, bytes)| { String::from_utf8_lossy(bytes).contains("HIDDEN_MGMT") })
    );
    let shown = handle.set_output_window(Some(main)).expect("show output");
    assert!(seeded(shown).contains("HIDDEN_MGMT"));
    handle.skip_output().expect("skip output");
    tmux(
        &core,
        &host,
        &[
            "-L",
            "mgmt",
            "send-keys",
            "-t",
            &pane,
            "printf 'SKIPPED_%s\\n' MGMT",
            "Enter",
        ],
    );
    shows("SKIPPED_MGMT");
    assert!(seeded(handle.snapshot().expect("snapshot after skipping")).contains("SKIPPED_MGMT"));

    // Names reach tmux literally.
    handle
        .rename_window(main, "it's #S ~".into())
        .expect("rename window");
    handle
        .rename_session("renamed #S 'box'".into())
        .expect("rename session");
    let renamed = listed();
    let mgmt = renamed.iter().find(|s| s.session.id == session.id).unwrap();
    assert_eq!(mgmt.session.name, "renamed #S 'box'");
    assert_eq!(
        mgmt.windows
            .iter()
            .find(|window| window.id == main)
            .unwrap()
            .name,
        "it's #S ~"
    );

    // Kills: a pane leaves its window, a held window leaves its session, and the session ends the lease.
    let other_pane = swapped
        .panes
        .iter()
        .find(|pane| pane.id != target)
        .unwrap()
        .id;
    handle.kill_pane(other_pane).expect("kill pane");
    let alone = window_where(&handle, main, "the killed pane", |window| {
        window.panes.len() == 1
    });
    assert_eq!(alone.panes[0].id, target);
    handle
        .size_window(extra.window_id, grid(80, 24), true)
        .expect("hold the extra window");
    handle.kill_window(extra.window_id).expect("kill window");
    let left_windows = listed();
    let mgmt = left_windows
        .iter()
        .find(|s| s.session.id == session.id)
        .unwrap();
    assert_eq!(
        mgmt.windows
            .iter()
            .map(|window| window.id)
            .collect::<Vec<_>>(),
        [main]
    );
    handle.kill_session().expect("kill session");
    listener.wait_for("the lease's end", |state| !state.closed.is_empty());
    assert!(matches!(handle.snapshot(), Err(TntmuxError::Closed { .. })));
    assert_eq!(
        listed().iter().map(|s| s.session.id).collect::<Vec<_>>(),
        [second.session_id]
    );
    core.shutdown();
}
