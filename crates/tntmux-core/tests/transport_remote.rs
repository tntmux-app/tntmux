//! OpenSshTransport integration against a real host.
//!
//! Its live tests are `#[ignore]`d, so plain `cargo test` works anywhere:
//! they run with `--include-ignored` and `TNTMUX_TEST_HOST`, and fail
//! without it (docs/ci.md, "Live tests against your own host").
//!
//! All remote tmux state lives on a dedicated `-L tntmux-openssh-remote`
//! socket on the remote host, torn down with an explicit
//! `kill-server` on that socket only, never the default socket
//! (someone may be using it).

use std::sync::Arc;
use std::time::{Duration, Instant};

use tokio::io::{AsyncReadExt, AsyncWriteExt};

use tntmux_core::transport::{Connection, Host, OpenSshTransport, Transport};

const REMOTE_SOCKET: &str = "tntmux-openssh-remote";

fn test_host() -> String {
    std::env::var("TNTMUX_TEST_HOST")
        .ok()
        .filter(|host| !host.is_empty())
        .expect("set TNTMUX_TEST_HOST: this live test runs only against a configured host")
}

/// Serialize tests that talk to the live host: parallel test threads
/// each opening a ControlMaster flake with bare exit-255 ssh failures
/// under the burst, and the test host's load stays light.
/// Async-aware (each `#[tokio::test]` has its own runtime; the guard
/// is held across awaits).
static REMOTE_HOST: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// Tokio mutex (thread vs thread in this binary) plus an advisory file
/// lock: cargo runs test *binaries* in parallel too, and the other
/// live test binaries here talk to the live host. Blocking on the flock
/// is fine, since each `#[tokio::test]` runs on its own runtime with only
/// this test on it.
struct RemoteGuard {
    _thread: tokio::sync::MutexGuard<'static, ()>,
    _cross_process: std::fs::File,
}

async fn lock_remote() -> RemoteGuard {
    let thread = REMOTE_HOST.lock().await;
    let path = std::env::temp_dir().join("tntmux-live-host.lock");
    let file = std::fs::File::create(&path).expect("create live-host lock file");
    file.lock().expect("flock live-host lock file");
    RemoteGuard {
        _thread: thread,
        _cross_process: file,
    }
}

fn argv(args: &[&str]) -> Vec<String> {
    args.iter().map(|s| s.to_string()).collect()
}

/// A transport with a fresh runtime dir (provably cold ControlMaster),
/// removed on drop even when the test panics.
struct FreshTransport(OpenSshTransport);

impl std::ops::Deref for FreshTransport {
    type Target = OpenSshTransport;

    fn deref(&self) -> &OpenSshTransport {
        &self.0
    }
}

impl Drop for FreshTransport {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(self.0.runtime_dir());
    }
}

fn fresh_transport(tag: &str) -> FreshTransport {
    let dir = std::env::temp_dir().join(format!(
        "tntmux-openssh-remote-{}-{tag}",
        std::process::id()
    ));
    FreshTransport(OpenSshTransport::with_runtime_dir(dir).expect("runtime dir"))
}

/// Tear down this transport's ControlMaster so `ControlPersist=60s`
/// masters don't accumulate across test runs.
fn control_exit(transport: &OpenSshTransport, host: &str) {
    let _ = std::process::Command::new("ssh")
        .arg("-o")
        .arg(format!(
            "ControlPath={}/cm-%C",
            transport.runtime_dir().display()
        ))
        .arg("-O")
        .arg("exit")
        .arg("--")
        .arg(host)
        .output();
}

const NASTY: &[&str] = &[
    "",
    r#"it's "weird" $HOME"#,
    "x'; rm -rf ~; '",
    "`id`",
    "$(id)",
    "a b\tc",
    "new\nline",
    " - -- -n",
    "attaché 🦀",
    "\\'\\'\\",
    "*",
    "~",
];

#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn remote_printf_round_trips_nasty_strings() {
    let host = test_host();
    let _serial = lock_remote().await;
    let transport = fresh_transport("printf");
    let conn = transport
        .connect(&Host {
            name: host.clone(),
            ..Default::default()
        })
        .await
        .expect("connect");

    for s in NASTY {
        let out = conn
            .exec(&argv(&["printf", "%s\\000", s]))
            .await
            .expect("exec printf");
        assert!(
            out.success(),
            "printf {s:?} failed: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        assert_eq!(
            out.stdout,
            [s.as_bytes(), &[0]].concat(),
            "{s:?} mangled in transit"
        );
    }
    control_exit(&transport, &host);
}

/// A session named `it's "weird" $HOME` can
/// be created, listed, and killed remotely.
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn remote_session_lifecycle_with_weird_name() {
    let host = test_host();
    let _serial = lock_remote().await;
    let transport = fresh_transport("lifecycle");
    let conn = transport
        .connect(&Host {
            name: host.clone(),
            ..Default::default()
        })
        .await
        .expect("connect");

    let result = lifecycle(&conn).await;

    // Cleanup runs regardless of the verdict: `kill-server` on THIS TEST'S socket.
    let _ = conn
        .exec(&argv(&["tmux", "-L", REMOTE_SOCKET, "kill-server"]))
        .await;
    control_exit(&transport, &host);
    if let Err(e) = result {
        panic!("{e}");
    }
}

async fn lifecycle(conn: &Arc<dyn Connection>) -> Result<(), String> {
    let name = r#"it's "weird" $HOME"#;

    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            REMOTE_SOCKET,
            "new-session",
            "-d",
            "-s",
            name,
        ]))
        .await
        .map_err(|e| e.to_string())?;
    if !out.success() {
        return Err(format!(
            "new-session failed: {}",
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            REMOTE_SOCKET,
            "has-session",
            "-t",
            name,
        ]))
        .await
        .map_err(|e| e.to_string())?;
    if !out.success() {
        return Err(format!(
            "has-session failed: {}",
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    // Machine-readable listing; the name must come back byte-identical.
    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            REMOTE_SOCKET,
            "list-sessions",
            "-F",
            "#{session_name}",
        ]))
        .await
        .map_err(|e| e.to_string())?;
    let listed = String::from_utf8_lossy(&out.stdout);
    if !listed.lines().any(|l| l == name) {
        return Err(format!(
            "session name mangled; list-sessions gave {listed:?}"
        ));
    }

    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            REMOTE_SOCKET,
            "kill-session",
            "-t",
            name,
        ]))
        .await
        .map_err(|e| e.to_string())?;
    if !out.success() {
        return Err(format!(
            "kill-session failed: {}",
            String::from_utf8_lossy(&out.stderr)
        ));
    }

    // No strays: the server on the test's socket should now have no sessions
    // ("no server running" is the usual, also-acceptable shape).
    let out = conn
        .exec(&argv(&[
            "tmux",
            "-L",
            REMOTE_SOCKET,
            "list-sessions",
            "-F",
            "#{session_name}",
        ]))
        .await
        .map_err(|e| e.to_string())?;
    if out.success() && !out.stdout.is_empty() {
        return Err(format!(
            "stray sessions left behind: {:?}",
            String::from_utf8_lossy(&out.stdout)
        ));
    }
    Ok(())
}

#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn open_stream_cat_round_trip() {
    let host = test_host();
    let _serial = lock_remote().await;
    let transport = fresh_transport("stream");
    let conn = transport
        .connect(&Host {
            name: host.clone(),
            ..Default::default()
        })
        .await
        .expect("connect");

    let mut stream = conn
        .open_stream(&argv(&["cat"]))
        .await
        .expect("open_stream");
    let payload = b"streaming \x1b[1m bytes \x00 with nasties: 'it'\\''s' \xf0\x9f\xa6\x80\n";
    stream.stdin().write_all(payload).await.expect("write");
    stream.stdin().flush().await.expect("flush");
    stream.close_stdin(); // EOF: fd must actually close, not just flush

    let mut echoed = Vec::new();
    stream
        .stdout
        .read_to_end(&mut echoed)
        .await
        .expect("read stdout");
    assert_eq!(echoed, payload, "cat did not echo bytes verbatim");

    let code = stream.wait().await.expect("wait");
    assert_eq!(code, Some(0), "cat exited non-zero");
    control_exit(&transport, &host);
}

/// ControlMaster amortization: a warm exec channel must be much cheaper
/// than the cold connect. Timings are printed (run with --nocapture).
#[tokio::test]
#[ignore = "live: set TNTMUX_TEST_HOST and run with --include-ignored"]
async fn controlmaster_amortizes_connection_cost() {
    let host = test_host();
    // Fresh runtime dir => provably no pre-existing master => cold.
    let _serial = lock_remote().await;
    let transport = fresh_transport("timing");
    let conn = transport
        .connect(&Host {
            name: host.clone(),
            ..Default::default()
        })
        .await
        .expect("connect");

    let t0 = Instant::now();
    let out = conn.exec(&argv(&["true"])).await.expect("cold exec");
    let cold = t0.elapsed();
    assert!(
        out.success(),
        "cold exec failed (exit {:?}): {}",
        out.exit_code,
        String::from_utf8_lossy(&out.stderr)
    );

    let mut warm = Vec::new();
    for i in 0..5 {
        let t = Instant::now();
        let out = conn.exec(&argv(&["true"])).await.expect("warm exec");
        assert!(
            out.success(),
            "warm exec {i} failed (exit {:?}): {}",
            out.exit_code,
            String::from_utf8_lossy(&out.stderr)
        );
        warm.push(t.elapsed());
    }
    warm.sort();
    let warm_median = warm[2];

    eprintln!("controlmaster timing: cold={cold:?} warm(median of 5)={warm_median:?}");
    assert!(
        warm_median < cold,
        "warm exec ({warm_median:?}) not cheaper than cold connect ({cold:?})"
    );
    control_exit(&transport, &host);
}

/// Local failure shape (no TNTMUX_TEST_HOST needed): an unreachable
/// host must come back as a non-zero `ExecOutput` promptly: neither a
/// hang nor a local `TransportError`.
#[tokio::test]
async fn unreachable_host_fails_fast_with_nonzero_exit() {
    let transport = fresh_transport("unreachable");
    let conn = transport
        .connect(&Host {
            // RFC 2606 reserved TLD: guaranteed NXDOMAIN.
            name: "tntmux-no-such-host.invalid".to_string(),
            ..Default::default()
        })
        .await
        .expect("connect");

    let out = tokio::time::timeout(Duration::from_secs(30), conn.exec(&argv(&["true"])))
        .await
        .expect("ssh hung on an unresolvable host")
        .expect("exec");
    assert!(!out.success(), "ssh claimed success on a nonexistent host");
    assert!(!out.stderr.is_empty(), "no diagnostic on stderr");
}
