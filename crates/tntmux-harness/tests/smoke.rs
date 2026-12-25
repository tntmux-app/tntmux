//! Harness smoke tests. Gated on `TNTMUX_DOCKER_HARNESS=1`.
//!
//! Serialized via `LOCK`: `sweep()` removes every container of this run,
//! so a test running it in parallel with another test would remove that
//! test's live container mid-use.

use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::Mutex;

use tntmux_harness::{LABEL_KEY, Sshd, TMUX_VERSIONS, image, run_id, sweep};

static LOCK: Mutex<()> = Mutex::new(());

fn ssh_out(sshd: &Sshd, cmd: &str) -> std::process::Output {
    Command::new("ssh")
        .args(sshd.ssh_option_args())
        .args(["--", "127.0.0.1", cmd])
        .output()
        .expect("spawn ssh")
}

/// Every matrix version container reports exactly its pinned `tmux -V`.
/// One test (not five) so containers start sequentially: image layers
/// are shared and the whole loop is a few seconds.
#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn matrix_versions_report_exactly() {
    tntmux_harness::require();
    let _guard = LOCK.lock().unwrap();
    for v in TMUX_VERSIONS {
        let sshd = Sshd::start(v).expect("start container");
        let out = ssh_out(&sshd, "tmux -V");
        assert!(
            out.status.success(),
            "tmux -V failed for {v}: {}",
            String::from_utf8_lossy(&out.stderr)
        );
        let got = String::from_utf8_lossy(&out.stdout);
        assert_eq!(got.trim(), format!("tmux {v}"), "wrong tmux on PATH");
    }
}

/// sshd must enforce auth: a key that was never authorized is rejected.
#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn unauthorized_key_is_rejected() {
    tntmux_harness::require();
    let _guard = LOCK.lock().unwrap();
    let sshd = Sshd::start("3.6").expect("start container");

    // Fresh keypair, never sent to the container.
    let dir = sshd.dir().join("intruder");
    std::fs::create_dir_all(&dir).unwrap();
    let key = dir.join("id_ed25519");
    assert!(
        Command::new("ssh-keygen")
            .args(["-q", "-t", "ed25519", "-N", ""])
            .arg("-f")
            .arg(&key)
            .status()
            .unwrap()
            .success()
    );

    let out = Command::new("ssh")
        .args([
            "-o",
            "User=tntmux",
            "-o",
            &format!("Port={}", sshd.port()),
            "-o",
            &format!("IdentityFile={}", key.display()),
            "-o",
            "IdentitiesOnly=yes",
            "-o",
            "StrictHostKeyChecking=no",
            "-o",
            "UserKnownHostsFile=/dev/null",
            "-o",
            "BatchMode=yes",
            "--",
            "127.0.0.1",
            "true",
        ])
        .output()
        .expect("spawn ssh");
    assert!(!out.status.success(), "unauthorized key must not log in");
}

/// `Drop` removes the container; `sweep()` catches leaks (such as a test that
/// panicked before `Drop`, simulated here with `mem::forget`).
#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn drop_and_sweep_leave_no_containers() {
    tntmux_harness::require();
    let _guard = LOCK.lock().unwrap();

    // Normal path: `Drop` removes.
    let sshd = Sshd::start("3.6").expect("start container");
    let id = sshd.container_id().to_string();
    drop(sshd);
    assert_eq!(count(&id), 0, "Drop must remove the container");

    // Leak path: forget the handle, sweep must reap it.
    let leaked = Sshd::start("3.6").expect("start container");
    let leaked_id = leaked.container_id().to_string();
    let _scratch = Scratch(leaked.dir().to_path_buf());
    std::mem::forget(leaked);
    assert!(sweep().expect("sweep") >= 1, "sweep must reap the leak");
    assert_eq!(count(&leaked_id), 0, "leaked container must be gone");
}

/// How many containers (running or not) have this exact ID.
fn count(id: &str) -> usize {
    let out = Command::new("docker")
        .args(["ps", "-aq", "--filter", &format!("id={id}")])
        .output()
        .unwrap();
    out.stdout.iter().filter(|&&b| b == b'\n').count()
}

/// A created (never started) container with run id `run`'s label,
/// removed on drop.
struct Removed(String);

impl Removed {
    fn create(run: &str) -> Self {
        let out = Command::new("docker")
            .args(["create", "--label", &format!("{LABEL_KEY}={run}")])
            .arg(image().expect("harness image"))
            .output()
            .expect("docker create");
        assert!(out.status.success(), "{out:?}");
        Self(String::from_utf8_lossy(&out.stdout).trim().to_string())
    }
}

impl Drop for Removed {
    fn drop(&mut self) {
        let _ = Command::new("docker").args(["rm", "-f", &self.0]).output();
    }
}

/// Removes a forgotten [`Sshd`]'s scratch dir on drop.
struct Scratch(PathBuf);

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// The Docker daemon is shared: `sweep()` must leave another run's
/// containers alone, and `scripts/harness/sweep.sh <run id>` removes
/// exactly the named run's.
#[test]
#[ignore = "harness: needs Docker and TNTMUX_DOCKER_HARNESS=1; run with --include-ignored"]
fn sweeps_touch_only_their_own_run() {
    tntmux_harness::require();
    let _guard = LOCK.lock().unwrap();

    // Two other runs' containers: created, never started (nothing to wait
    // for), and removed by their guards should an assertion fail first.
    let other_run = format!("{}-other", run_id());
    let other_guard = Removed::create(&other_run);
    let other = &other_guard.0;
    let bystander_guard = Removed::create(&format!("{}-bystander", run_id()));
    let bystander = &bystander_guard.0;

    let own = Sshd::start("3.6").expect("start container");
    let own_id = own.container_id().to_string();
    let _scratch = Scratch(own.dir().to_path_buf());
    std::mem::forget(own);
    assert!(
        sweep().expect("sweep") >= 1,
        "sweep must reap this run's leak"
    );
    assert_eq!(count(&own_id), 0, "this run's leak must be gone");
    assert_eq!(count(other), 1, "sweep must spare another run's container");
    assert_eq!(
        count(bystander),
        1,
        "sweep must spare another run's container"
    );

    let script = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../scripts/harness/sweep.sh");
    for refused in ["", "a b", "x,label=y"] {
        let out = Command::new(&script)
            .arg(refused)
            .output()
            .expect("run sweep.sh");
        assert!(
            !out.status.success(),
            "sweep.sh must refuse run id {refused:?}"
        );
    }
    assert_eq!(count(other), 1, "a refused sweep must remove nothing");
    let out = Command::new(&script)
        .arg(&other_run)
        .output()
        .expect("run sweep.sh");
    assert!(out.status.success(), "{out:?}");
    assert_eq!(
        count(other),
        0,
        "sweep.sh must remove the named run's container"
    );
    assert_eq!(count(bystander), 1, "sweep.sh must spare every other run");
}
