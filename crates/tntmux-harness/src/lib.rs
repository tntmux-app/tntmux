//! sshd-in-Docker test harness with a pinned tmux version matrix.
//!
//! Each [`Sshd`] is one container from the harness image (built by
//! `scripts/harness/build-image.sh`): OpenSSH with key-only auth for user
//! `tntmux`, and the requested tmux version on PATH. Auth keys are
//! generated fresh per instance; sshd host keys are generated fresh per
//! container.
//!
//! Other runs, from another checkout or CI on the same machine, may share
//! the Docker daemon, so nothing here touches another run's containers or
//! image:
//! - the image is one image ID per process ([`image`]): `$TNTMUX_HARNESS_IMAGE`
//!   (CI resolves it once per run), else this checkout's content tag
//!   resolved at first use, never a shared mutable alias;
//! - containers are labeled `tntmux-harness=<run id>` ([`run_id`]:
//!   `$TNTMUX_HARNESS_RUN_ID`, else fresh per process) and removed on
//!   [`Drop`]; [`sweep`] removes this run's stragglers only, and
//!   `scripts/harness/sweep.sh <run id>` a named run's.
//!
//! Gating convention: tests that need this harness are `#[ignore]`d with a
//! reason starting `harness:`, so a plain `cargo test` reports them as not
//! run. CI includes them (`--include-ignored`) with `TNTMUX_DOCKER_HARNESS=1`
//! set, and each calls [`require`] first, so included without it, it fails.
//! The live tests against a real host are `#[ignore]`d too, as `live:`.
//!
//! Blocking by design (`std::process` only): call from async tests
//! during setup/teardown; container management is not on any hot path.

use std::io;
use std::path::{Path, PathBuf};
use std::process::Command;
use std::sync::OnceLock;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

/// The label key on every harness container; its value is the [`run_id`].
pub const LABEL_KEY: &str = "tntmux-harness";
/// Names this run's label value; shared by every process of one CI run.
pub const RUN_ID_ENV: &str = "TNTMUX_HARNESS_RUN_ID";
/// The harness image (an image ID) for this run.
pub const IMAGE_ENV: &str = "TNTMUX_HARNESS_IMAGE";
pub const USER: &str = "tntmux";
/// Password-auth test user; the password is set per container from the
/// `PW_USER_PASSWORD` env passed to [`Sshd::start_password_auth`].
pub const PW_USER: &str = "tntmuxpw";
/// Versions baked into the image; must match scripts/harness/pins.sh.
pub const TMUX_VERSIONS: &[&str] = &["3.2a", "3.3a", "3.4", "3.5a", "3.6", "3.8"];

const READY_TIMEOUT: Duration = Duration::from_secs(60);

static INSTANCE: AtomicUsize = AtomicUsize::new(0);

/// True when harness-gated tests should run.
pub fn enabled() -> bool {
    std::env::var("TNTMUX_DOCKER_HARNESS").is_ok_and(|v| v == "1")
}

/// Panics unless the harness is enabled: a harness test runs only when it's
/// asked for, and then it must never pass without the harness.
pub fn require() {
    assert!(
        enabled(),
        "this test needs the Docker harness: build its image with scripts/harness/build-image.sh \
         and set TNTMUX_DOCKER_HARNESS=1"
    );
}

/// This run's label value: `$TNTMUX_HARNESS_RUN_ID`, else a fresh id for
/// this process. Panics on an id `scripts/harness/sweep.sh` would refuse.
pub fn run_id() -> &'static str {
    static RUN_ID: OnceLock<String> = OnceLock::new();
    RUN_ID.get_or_init(|| match std::env::var(RUN_ID_ENV) {
        Ok(id) if !id.is_empty() => {
            assert!(
                id.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b)),
                "{RUN_ID_ENV}={id:?} must match [A-Za-z0-9_.-]+"
            );
            id
        }
        _ => {
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_nanos());
            format!("local-{}-{nanos}", std::process::id())
        }
    })
}

/// This run's container label, `tntmux-harness=<run id>`.
pub fn label() -> String {
    format!("{LABEL_KEY}={}", run_id())
}

/// This process's harness image ID, resolved once: `$TNTMUX_HARNESS_IMAGE`,
/// else this checkout's content tag. Pinning the ID means a concurrent
/// build in another checkout cannot switch the image mid-run. A failure
/// is not cached: the next call tries again.
pub fn image() -> io::Result<&'static str> {
    static IMAGE: OnceLock<String> = OnceLock::new();
    if let Some(id) = IMAGE.get() {
        return Ok(id);
    }
    let id = resolve_image().map_err(io::Error::other)?;
    Ok(IMAGE.get_or_init(|| id))
}

fn resolve_image() -> Result<String, String> {
    let reference = match std::env::var(IMAGE_ENV) {
        Ok(image) if !image.is_empty() => image,
        _ => {
            let script =
                Path::new(env!("CARGO_MANIFEST_DIR")).join("../../scripts/harness/build-image.sh");
            let out = Command::new(&script)
                .arg("--print-tag")
                .output()
                .map_err(|e| format!("{}: {e}", script.display()))?;
            if !out.status.success() {
                return Err(format!(
                    "{} --print-tag failed: {}",
                    script.display(),
                    String::from_utf8_lossy(&out.stderr)
                ));
            }
            String::from_utf8_lossy(&out.stdout).trim().to_string()
        }
    };
    let inspect = Command::new("docker")
        .args(["image", "inspect", "--format", "{{.Id}}", &reference])
        .output()
        .map_err(|e| format!("docker image inspect: {e}"))?;
    let id = String::from_utf8_lossy(&inspect.stdout).trim().to_string();
    if !inspect.status.success() || id.is_empty() {
        return Err(format!(
            "harness image {reference} not found — run scripts/harness/build-image.sh"
        ));
    }
    Ok(id)
}

pub struct Sshd {
    container_id: String,
    port: u16,
    tmux_version: String,
    dir: PathBuf,
}

impl Sshd {
    /// Start a container running sshd with the given tmux version on
    /// PATH, generate a fresh client keypair authorized for it, and
    /// wait until sshd accepts connections.
    pub fn start(tmux_version: &str) -> io::Result<Self> {
        Self::start_with(tmux_version, &[])
    }

    /// Like [`start`](Self::start), plus a password for the
    /// [`PW_USER`] account so password-auth tests have a server side.
    /// The probe still logs in as [`USER`] by key.
    pub fn start_password_auth(tmux_version: &str, password: &str) -> io::Result<Self> {
        Self::start_with(tmux_version, &[("PW_USER_PASSWORD", password)])
    }

    fn start_with(tmux_version: &str, extra_env: &[(&str, &str)]) -> io::Result<Self> {
        if !TMUX_VERSIONS.contains(&tmux_version) {
            return Err(io::Error::other(format!(
                "unknown tmux version {tmux_version:?}; image has {TMUX_VERSIONS:?}"
            )));
        }
        let image = image()?;
        let label = label();

        let dir = std::env::temp_dir().join(format!(
            "tntmux-harness-{}-{}",
            std::process::id(),
            INSTANCE.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir_all(&dir)?;
        let key = dir.join("id_ed25519");
        run_ok(
            Command::new("ssh-keygen")
                .args(["-q", "-t", "ed25519", "-N", ""])
                .arg("-f")
                .arg(&key),
            "ssh-keygen",
        )?;
        let pubkey = std::fs::read_to_string(dir.join("id_ed25519.pub"))?;

        let mut run_cmd = Command::new("docker");
        run_cmd
            .args(["run", "-d", "--label", &label])
            .args(["-e", &format!("TMUX_VERSION={tmux_version}")])
            .args(["-e", &format!("AUTHORIZED_KEYS={}", pubkey.trim())]);
        for (name, value) in extra_env {
            run_cmd.args(["-e", &format!("{name}={value}")]);
        }
        let run = run_cmd.args(["-p", "127.0.0.1:0:22"]).arg(image).output()?;
        if !run.status.success() {
            return Err(io::Error::other(format!(
                "docker run failed: {}",
                String::from_utf8_lossy(&run.stderr)
            )));
        }
        let container_id = String::from_utf8_lossy(&run.stdout).trim().to_string();

        let mut sshd = Self {
            container_id,
            port: 0,
            tmux_version: tmux_version.to_string(),
            dir,
        };
        // From here on, Drop removes the container on any error path.
        sshd.port = sshd.published_port()?;
        sshd.wait_ready()?;
        Ok(sshd)
    }

    fn published_port(&self) -> io::Result<u16> {
        let out = Command::new("docker")
            .args(["port", &self.container_id, "22/tcp"])
            .output()?;
        let text = String::from_utf8_lossy(&out.stdout);
        // "127.0.0.1:49153" (possibly one line per address family)
        text.lines()
            .filter_map(|l| l.rsplit(':').next())
            .find_map(|p| p.trim().parse().ok())
            .ok_or_else(|| io::Error::other(format!("cannot parse docker port output: {text:?}")))
    }

    /// Probe until ssh logins succeed. Also the re-learn step after
    /// [`network_connect`](Self::network_connect): the accept-new probes
    /// pin the (new) published port in the scratch known_hosts.
    pub fn wait_ready(&self) -> io::Result<()> {
        let deadline = Instant::now() + READY_TIMEOUT;
        loop {
            let probe = Command::new("ssh")
                .args(self.ssh_option_args())
                .args(["--", "127.0.0.1", "true"])
                .output()?;
            if probe.status.success() {
                return Ok(());
            }
            // Fail fast if the container died (or was removed) rather
            // than burning the whole deadline on connection refusals.
            let state = Command::new("docker")
                .args(["inspect", "-f", "{{.State.Running}}", &self.container_id])
                .output()?;
            if !state.status.success() || String::from_utf8_lossy(&state.stdout).trim() != "true" {
                let logs = Command::new("docker")
                    .args(["logs", "--tail", "10", &self.container_id])
                    .output()
                    .map(|o| {
                        String::from_utf8_lossy(&o.stdout).to_string()
                            + &String::from_utf8_lossy(&o.stderr)
                    })
                    .unwrap_or_default();
                return Err(io::Error::other(format!(
                    "sshd container {} is not running (removed or crashed); last logs:\n{logs}",
                    self.container_id
                )));
            }
            if Instant::now() >= deadline {
                return Err(io::Error::other(format!(
                    "sshd container {} not ready within {READY_TIMEOUT:?}: {}",
                    self.container_id,
                    String::from_utf8_lossy(&probe.stderr)
                )));
            }
            #[expect(
                clippy::disallowed_methods,
                reason = "the container's sshd starts on its own clock, which tokio's paused clock can't drive"
            )]
            std::thread::sleep(Duration::from_millis(200));
        }
    }

    /// The ssh `-o`/`-i`/`-p` arguments that address this container:
    /// pass to `OpenSshTransport::with_extra_ssh_options` (host name
    /// `127.0.0.1`) or to a raw `ssh` invocation.
    pub fn ssh_option_args(&self) -> Vec<String> {
        vec![
            "-o".into(),
            format!("User={USER}"),
            "-o".into(),
            format!("Port={}", self.port),
            "-o".into(),
            format!("IdentityFile={}", self.key_path().display()),
            "-o".into(),
            "IdentitiesOnly=yes".into(),
            "-o".into(),
            "StrictHostKeyChecking=accept-new".into(),
            "-o".into(),
            format!(
                "UserKnownHostsFile={}",
                self.dir.join("known_hosts").display()
            ),
            "-o".into(),
            "BatchMode=yes".into(),
        ]
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn key_path(&self) -> PathBuf {
        self.dir.join("id_ed25519")
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    pub fn tmux_version(&self) -> &str {
        &self.tmux_version
    }

    pub fn container_id(&self) -> &str {
        &self.container_id
    }

    /// Freeze the container (cgroup freezer): the host kernel keeps
    /// ACKing TCP but sshd falls silent at the SSH layer. This is the pure
    /// keepalive case, with no RST. Undo with [`unpause`](Self::unpause).
    pub fn pause(&self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["pause", &self.container_id]),
            "docker pause",
        )
    }

    /// Resume a [`pause`](Self::pause)d container; established
    /// connections and the published port survive.
    pub fn unpause(&self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["unpause", &self.container_id]),
            "docker unpause",
        )
    }

    /// SIGKILL the container's init: the network stack resets
    /// established connections immediately. This is the fast-death case.
    pub fn kill(&self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["kill", &self.container_id]),
            "docker kill",
        )
    }

    /// Graceful stop (SIGTERM, docker's 10 s grace, then SIGKILL): the
    /// orderly server-shutdown case, where sshd exits and the network stack
    /// tears the connections down. Slower than [`kill`](Self::kill) but
    /// still far under the keepalive bound.
    pub fn stop(&self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["stop", &self.container_id]),
            "docker stop",
        )
    }

    /// Cut the container off the default bridge network. docker-proxy
    /// dies with the port binding, so the client sees RST fast (not the
    /// keepalive-bound silence of [`pause`](Self::pause)).
    pub fn network_disconnect(&self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["network", "disconnect", "bridge", &self.container_id]),
            "docker network disconnect",
        )
    }

    /// Reconnect after [`network_disconnect`](Self::network_disconnect).
    /// Docker re-publishes `22/tcp` on a *new* host port, which this
    /// refreshes in `self.port`, so callers must re-run
    /// [`wait_ready`](Self::wait_ready) (it re-probes sshd and learns the
    /// new `[127.0.0.1]:port` host-key pin into the scratch known_hosts)
    /// before connecting again.
    pub fn network_connect(&mut self) -> io::Result<()> {
        run_ok(
            Command::new("docker").args(["network", "connect", "bridge", &self.container_id]),
            "docker network connect",
        )?;
        self.port = self.published_port()?;
        Ok(())
    }
}

impl Drop for Sshd {
    fn drop(&mut self) {
        let _ = Command::new("docker")
            .args(["rm", "-f", &self.container_id])
            .output();
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

/// Remove every container carrying this run's label (leak backstop for
/// panicking tests). Returns how many were removed. Other runs' containers
/// are never touched; `scripts/harness/sweep.sh <run id>` removes a named
/// run's, for example after a killed process.
///
/// This removes this run's OTHER live containers too, so only call it when no
/// harness container of this run is in use (suite start/end, or tests
/// serialized behind a shared lock as in `tests/smoke.rs`).
pub fn sweep() -> io::Result<usize> {
    let ls = Command::new("docker")
        .args(["ps", "-aq", "--filter", &format!("label={}", label())])
        .output()?;
    if !ls.status.success() {
        return Err(io::Error::other(format!(
            "docker ps failed: {}",
            String::from_utf8_lossy(&ls.stderr)
        )));
    }
    let ids: Vec<&str> = std::str::from_utf8(&ls.stdout)
        .unwrap_or("")
        .lines()
        .filter(|l| !l.is_empty())
        .collect();
    for id in &ids {
        let _ = Command::new("docker").args(["rm", "-f", id]).output();
    }
    Ok(ids.len())
}

fn run_ok(cmd: &mut Command, what: &str) -> io::Result<()> {
    let out = cmd.output()?;
    if out.status.success() {
        Ok(())
    } else {
        Err(io::Error::other(format!(
            "{what} failed: {}",
            String::from_utf8_lossy(&out.stderr)
        )))
    }
}
