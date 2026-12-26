//! Narrow visibility proof: real minimum/current tmux, actual wire counters,
//! remote producer progress, and authoritative resume. No broad transport matrix.
use async_trait::async_trait;
use std::collections::BTreeMap;
use std::pin::Pin;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::Duration;
use tntmux_core::client::{CoreClient, Delivery, EventReceiver, SessionEvent, StructureChange};
use tntmux_core::control::frame::{Event, FrameParser, WindowId};
use tntmux_core::energy::EnergyStats;
use tntmux_core::transport::{
    Connection, ExecOutput, ExecStream, Host, OpenSshTransport, Transport, TransportError,
};
use tntmux_harness::Sshd;
use tokio::io::{AsyncRead, ReadBuf};

#[derive(Default)]
struct WireCounts {
    bytes: AtomicUsize,
    /// Every byte read, so a failed quiet-stream check can show what arrived.
    wire: Mutex<Vec<u8>>,
    panes: Mutex<BTreeMap<u64, usize>>,
    streams: AtomicUsize,
    /// `%pause` / `%continue` lines outside any reply block.
    pauses: AtomicUsize,
    continues: AtomicUsize,
}
impl WireCounts {
    fn pane(&self, id: u64) -> usize {
        *self.panes.lock().unwrap().get(&id).unwrap_or(&0)
    }
    /// The wire's text from byte `from` on.
    fn since(&self, from: usize) -> String {
        String::from_utf8_lossy(&self.wire.lock().unwrap()[from..]).into_owned()
    }
}
struct CountingRead {
    inner: Box<dyn AsyncRead + Unpin + Send>,
    parser: FrameParser,
    counts: Arc<WireCounts>,
}
impl AsyncRead for CountingRead {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let result = Pin::new(&mut self.inner).poll_read(cx, buf);
        if matches!(result, Poll::Ready(Ok(()))) {
            let bytes = &buf.filled()[before..];
            self.counts.wire.lock().unwrap().extend_from_slice(bytes);
            self.counts.bytes.fetch_add(bytes.len(), Ordering::SeqCst);
            for event in self.parser.feed(bytes) {
                match event {
                    Event::Output { pane, data } | Event::ExtendedOutput { pane, data, .. } => {
                        *self.counts.panes.lock().unwrap().entry(pane.0).or_default() += data.len();
                    }
                    Event::Pause { .. } => {
                        self.counts.pauses.fetch_add(1, Ordering::SeqCst);
                    }
                    Event::Continue { .. } => {
                        self.counts.continues.fetch_add(1, Ordering::SeqCst);
                    }
                    _ => {}
                }
            }
        }
        result
    }
}
struct CountingTransport {
    inner: OpenSshTransport,
    counts: Arc<WireCounts>,
}
struct CountingConnection {
    inner: Arc<dyn Connection>,
    counts: Arc<WireCounts>,
}
#[async_trait]
impl Transport for CountingTransport {
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        Ok(Arc::new(CountingConnection {
            inner: self.inner.connect(host).await?,
            counts: Arc::clone(&self.counts),
        }))
    }
}
#[async_trait]
impl Connection for CountingConnection {
    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        self.inner.exec(argv).await
    }
    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        let mut stream = self.inner.open_stream(argv).await?;
        let reader = std::mem::replace(&mut stream.stdout, Box::new(tokio::io::empty()));
        stream.stdout = Box::new(CountingRead {
            inner: reader,
            parser: FrameParser::new(),
            counts: Arc::clone(&self.counts),
        });
        self.counts.streams.fetch_add(1, Ordering::SeqCst);
        Ok(stream)
    }
}

/// The docker visibility proofs run one at a time: each streams two
/// producers through a container, and side by side they load the machine.
static SERIAL: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

async fn command(core: &CoreClient, host: &Host, args: &[&str]) -> String {
    let result = core
        .exec(
            host,
            &args.iter().map(|arg| (*arg).into()).collect::<Vec<_>>(),
        )
        .await
        .unwrap();
    assert_eq!(
        result.exit_code,
        Some(0),
        "{}",
        String::from_utf8_lossy(&result.stderr)
    );
    String::from_utf8(result.stdout).unwrap().trim().into()
}
async fn progress(core: &CoreClient, host: &Host, name: &str) -> u64 {
    // The producer rewrites the file in place, so a read can find it empty.
    loop {
        let text = command(
            core,
            host,
            &["cat", &format!("/tmp/tntmux-visibility-{name}")],
        )
        .await;
        if let Ok(value) = text.parse() {
            return value;
        }
    }
}
async fn wait_for_progress(core: &CoreClient, host: &Host, name: &str, before: u64) -> u64 {
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            let current = progress(core, host, name).await;
            if current >= before + 8 {
                return current;
            }
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    })
    .await
    .expect("the remote producer must keep running while its output is paused")
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn visibility_suppresses_real_tmux_wire_output_without_stalling_jobs_and_resumes_fresh() {
    tntmux_harness::require();
    let _serial = SERIAL.lock().await;
    for version in ["3.2a", "3.8"] {
        let sshd = Sshd::start(version).unwrap();
        let counts = Arc::new(WireCounts::default());
        let transport = CountingTransport {
            inner: OpenSshTransport::new()
                .unwrap()
                .with_extra_ssh_options(sshd.ssh_option_args()),
            counts: Arc::clone(&counts),
        };
        let energy = EnergyStats::new();
        let core = CoreClient::with_energy(Arc::new(transport), Arc::clone(&energy));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        let producer = |name| {
            format!(
                "i=0; while :; do i=$((i+1)); printf '{name}:%08d\\r\\n' \"$i\"; printf '%s' \"$i\" > /tmp/tntmux-visibility-{name}; sleep 0.02; done"
            )
        };
        // Both windows are named, so tmux never renames them itself. tmux 3.2a
        // (3.3a at times) auto-names a new window after its child before that
        // has exec'd ("tmux"), then about 0.5 s later `%window-renamed @0 sh`
        // reaches even a no-output client, which can land in the quiet
        // interval below.
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "visibility",
                "-n",
                "shown",
                "-x",
                "80",
                "-y",
                "24",
                "sh",
                "-c",
                &producer("a"),
            ],
        )
        .await;
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-window",
                "-d",
                "-t",
                "$0",
                "-n",
                "sibling",
                "sh",
                "-c",
                &producer("b"),
            ],
        )
        .await;
        let (first, _first_events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        let (second, _second_events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        first.set_output_window(Some(WindowId(0))).await.unwrap();
        second.set_output_window(Some(WindowId(1))).await.unwrap();
        assert_eq!(
            counts.streams.load(Ordering::SeqCst),
            1,
            "tiles share their control connection"
        );
        second.set_output_window(None).await.unwrap();
        let hidden_bytes = counts.pane(1);
        let visible_bytes = counts.pane(0);
        let hidden_before = progress(&core, &host, "b").await;
        let after = wait_for_progress(&core, &host, "b", hidden_before).await;
        assert_eq!(
            counts.pane(1),
            hidden_bytes,
            "hidden pane bytes must not cross SSH: tmux {version}"
        );
        assert!(
            counts.pane(0) > visible_bytes,
            "visible sibling remains live"
        );
        let resumed = second.set_output_window(Some(WindowId(1))).await.unwrap();
        let pane = &resumed
            .windows
            .iter()
            .find(|window| window.id == WindowId(1))
            .unwrap()
            .panes[0];
        let seed = String::from_utf8(pane.seed_rows.concat()).unwrap();
        assert!(
            seed.contains(&format!("b:{after:08}")),
            "resume recaptures the current screen/scrollback, including hidden progress"
        );
        assert!(!pane.paused);

        first.set_output_window(None).await.unwrap();
        second.set_output_window(None).await.unwrap();
        let before = progress(&core, &host, "a").await;
        let bytes_before = counts.bytes.load(Ordering::SeqCst);
        let a_before = counts.pane(0);
        let b_before = counts.pane(1);
        wait_for_progress(&core, &host, "a", before).await;
        assert_eq!(counts.pane(0), a_before);
        assert_eq!(counts.pane(1), b_before);
        assert_eq!(
            counts.bytes.load(Ordering::SeqCst),
            bytes_before,
            "quiet control stream includes no title/program subscription traffic: tmux {version}: {:?}",
            counts.since(bytes_before)
        );
        // A rename still reaches the no-output client: the energy counters
        // see exactly one dormant notification, and every control-stream
        // byte on the wire is attributed to some kind.
        command(
            &core,
            &host,
            &["tmux", "rename-window", "-t", "@1", "renamed"],
        )
        .await;
        let dormant_renames = || {
            energy.snapshot(b"salt").hosts[0]
                .notifications
                .iter()
                .find(|kind| kind.kind == "window-renamed")
                .map_or(0, |kind| kind.dormant_lines)
        };
        tokio::time::timeout(Duration::from_secs(5), async {
            while dormant_renames() == 0 {
                tokio::time::sleep(Duration::from_millis(10)).await;
            }
        })
        .await
        .unwrap_or_else(|_| panic!("a hidden client still receives renames: tmux {version}"));
        tokio::time::sleep(Duration::from_millis(200)).await;
        let snapshot = energy.snapshot(b"salt");
        let kinds = &snapshot.hosts[0].notifications;
        let dormant: Vec<_> = kinds
            .iter()
            .filter(|kind| kind.dormant_lines > 0)
            .map(|kind| (kind.kind, kind.dormant_lines))
            .collect();
        // Nothing but renames reaches the idle client.
        assert!(
            !dormant.is_empty() && dormant.iter().all(|(kind, _)| *kind == "window-renamed"),
            "tmux {version}: {dormant:?}"
        );
        assert!(
            snapshot
                .events
                .iter()
                .all(|event| event.kind == "window-renamed")
        );
        // Compare at a quiet moment: the wire count must not move around the read.
        let tallied = || -> u64 {
            energy.snapshot(b"salt").hosts[0]
                .notifications
                .iter()
                .map(|kind| kind.active_bytes + kind.dormant_bytes)
                .sum()
        };
        let quiet = (0..50).find_map(|_| {
            let before = counts.bytes.load(Ordering::SeqCst) as u64;
            let total = tallied();
            (before == counts.bytes.load(Ordering::SeqCst) as u64 && total == before)
                .then_some(total)
        });
        assert!(
            quiet.is_some(),
            "every control byte has a kind: tmux {version}: {} != {}",
            tallied(),
            counts.bytes.load(Ordering::SeqCst)
        );
        first.set_output_window(Some(WindowId(0))).await.unwrap();
        assert_eq!(
            counts.streams.load(Ordering::SeqCst),
            1,
            "resume must retain the original connection"
        );
        eprintln!(
            "tmux {version}: hidden producer advanced {} ticks with 0 pane bytes; all-idle interval 0 control bytes; resume reused one stream",
            after - hidden_before
        );
        core.shutdown().await.unwrap();
    }
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn a_skipping_tile_pauses_real_tmux_output_until_its_next_snapshot_recaptures_it() {
    tntmux_harness::require();
    let _serial = SERIAL.lock().await;
    for version in ["3.2a", "3.8"] {
        let sshd = Sshd::start(version).unwrap();
        let counts = Arc::new(WireCounts::default());
        let transport = CountingTransport {
            inner: OpenSshTransport::new()
                .unwrap()
                .with_extra_ssh_options(sshd.ssh_option_args()),
            counts: Arc::clone(&counts),
        };
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "skipping",
                "-x",
                "80",
                "-y",
                "24",
                "sh",
                "-c",
                "i=0; while :; do i=$((i+1)); printf 'f:%08d\\r\\n' \"$i\"; printf '%s' \"$i\" > /tmp/tntmux-visibility-f; sleep 0.02; done",
            ],
        )
        .await;
        let (tile, _events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        tile.set_output_window(Some(WindowId(0))).await.unwrap();
        let live = counts.pane(0);
        let before = progress(&core, &host, "f").await;
        wait_for_progress(&core, &host, "f", before).await;
        assert!(
            counts.pane(0) > live,
            "tmux {version}: output flows before skipping"
        );

        tile.skip_output().await.unwrap();
        // The pause takes effect once tmux has read it; an exec round trip and a
        // short wait cover that, then no pane byte may cross SSH.
        let quiet_from = progress(&core, &host, "f").await;
        tokio::time::sleep(Duration::from_millis(200)).await;
        let paused_bytes = counts.pane(0);
        let after = wait_for_progress(&core, &host, "f", quiet_from).await;
        assert_eq!(
            counts.pane(0),
            paused_bytes,
            "a skipping tile's output must not cross SSH: tmux {version}"
        );

        let resumed = tile.snapshot().await.unwrap();
        let pane = &resumed.windows[0].panes[0];
        let seed = String::from_utf8(pane.seed_rows.concat()).unwrap();
        assert!(
            seed.contains(&format!("f:{after:08}")),
            "tmux {version}: the snapshot recaptures the progress made while paused"
        );
        assert!(
            !pane.paused,
            "tmux {version}: a skip is not a user-visible pause"
        );
        let resumed_bytes = counts.pane(0);
        let now = progress(&core, &host, "f").await;
        wait_for_progress(&core, &host, "f", now).await;
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert!(
            counts.pane(0) > resumed_bytes,
            "tmux {version}: output flows again after the snapshot"
        );
        eprintln!(
            "tmux {version}: the producer advanced {} ticks while its tile skipped, with 0 pane bytes",
            after - quiet_from
        );
        core.shutdown().await.unwrap();
    }
}

/// Deliveries within a second that would make the app fetch the screen
/// again: a resync, or a pause/continue structure change.
async fn refetches_after(events: &mut EventReceiver, watermark: u64) -> Vec<String> {
    let mut found = Vec::new();
    // The shown window keeps printing, so collect for a fixed second.
    let until = tokio::time::Instant::now() + Duration::from_secs(1);
    while let Ok(delivery) = tokio::time::timeout_at(until, events.recv()).await {
        match delivery {
            Delivery::ResyncRequired { latest_sequence } => {
                found.push(format!("resync@{latest_sequence}"));
            }
            Delivery::Event(event, _) if event.sequence > watermark => {
                if let SessionEvent::Structure(
                    change @ (StructureChange::PanePaused { .. }
                    | StructureChange::PaneContinued { .. }),
                ) = &event.event
                {
                    found.push(format!("{change:?}@{}", event.sequence));
                }
            }
            Delivery::Event(..) => {}
            Delivery::Closed(reason) => panic!("closed: {reason:?}"),
        }
    }
    found
}

#[tokio::test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
async fn wake_keeps_hidden_windows_paused_and_fetches_each_tile_once() {
    tntmux_harness::require();
    let _serial = SERIAL.lock().await;
    for &version in tntmux_harness::TMUX_VERSIONS {
        let sshd = Sshd::start(version).unwrap();
        let counts = Arc::new(WireCounts::default());
        let transport = CountingTransport {
            inner: OpenSshTransport::new()
                .unwrap()
                .with_extra_ssh_options(sshd.ssh_option_args()),
            counts: Arc::clone(&counts),
        };
        let core = CoreClient::new(Arc::new(transport));
        let host = Host {
            name: "127.0.0.1".into(),
            ..Default::default()
        };
        let producer = |name| {
            format!(
                "i=0; while :; do i=$((i+1)); printf '{name}:%08d\\r\\n' \"$i\"; printf '%s' \"$i\" > /tmp/tntmux-visibility-{name}; sleep 0.02; done"
            )
        };
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-session",
                "-d",
                "-s",
                "wake",
                "-x",
                "80",
                "-y",
                "24",
                "sh",
                "-c",
                &producer("shown"),
            ],
        )
        .await;
        command(
            &core,
            &host,
            &[
                "tmux",
                "new-window",
                "-d",
                "-t",
                "$0",
                "-n",
                "hidden",
                "sh",
                "-c",
                &producer("hidden"),
            ],
        )
        .await;
        let (tile, mut events) = core
            .open_session(host.clone(), "$0", None, None)
            .await
            .unwrap();
        // As the app does: flow control on.
        tile.enable_flow_control(1).await.unwrap();
        tile.set_output_window(Some(WindowId(0))).await.unwrap();
        let mut log = Vec::new();
        for round in 0..2 {
            // Background, then return showing the same window.
            tile.set_output_window(None)
                .await
                .unwrap_or_else(|e| panic!("tmux {version}: hide: {e:?} {log:?}"));
            let before = progress(&core, &host, "hidden").await;
            wait_for_progress(&core, &host, "hidden", before).await;
            let (pauses, continues) = (
                counts.pauses.load(Ordering::SeqCst),
                counts.continues.load(Ordering::SeqCst),
            );
            let woke = tile
                .set_output_window(Some(WindowId(0)))
                .await
                .unwrap_or_else(|e| panic!("tmux {version}: wake: {e:?} {log:?}"));
            let refetches = refetches_after(&mut events, woke.watermark).await;
            let hidden_bytes = counts.pane(1);
            let before = progress(&core, &host, "hidden").await;
            wait_for_progress(&core, &host, "hidden", before).await;
            tokio::time::sleep(Duration::from_millis(300)).await;
            log.push(format!(
                "round {round}: standalone %pause +{} %continue +{}, refetches {refetches:?}, hidden bytes after wake +{}",
                counts.pauses.load(Ordering::SeqCst) - pauses,
                counts.continues.load(Ordering::SeqCst) - continues,
                counts.pane(1) - hidden_bytes,
            ));
            assert!(
                refetches.is_empty(),
                "tmux {version}: a wake fetches each tile once: {log:?}"
            );
            assert_eq!(
                counts.pane(1),
                hidden_bytes,
                "tmux {version}: a hidden window stays paused after a wake: {log:?}"
            );
        }
        // Switching the tile between windows resumes a paused pane while
        // the client is awake; that is a single fetch too.
        for (round, window) in [(2, 1), (3, 0)] {
            let (pauses, continues) = (
                counts.pauses.load(Ordering::SeqCst),
                counts.continues.load(Ordering::SeqCst),
            );
            let switched = tile
                .set_output_window(Some(WindowId(window)))
                .await
                .unwrap();
            let refetches = refetches_after(&mut events, switched.watermark).await;
            log.push(format!(
                "round {round} (show @{window}): standalone %pause +{} %continue +{}, refetches {refetches:?}",
                counts.pauses.load(Ordering::SeqCst) - pauses,
                counts.continues.load(Ordering::SeqCst) - continues,
            ));
            assert!(
                refetches.is_empty(),
                "tmux {version}: a window switch fetches the tile once: {log:?}"
            );
        }
        eprintln!("tmux {version}: {log:?}");
        core.shutdown().await.unwrap();
    }
}
