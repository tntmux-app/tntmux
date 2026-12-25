//! `OpenSshTransport`: shells out to the system `ssh` with a per-host
//! ControlMaster (ARCHITECTURE.md, "Transport").
//!
//! - `ControlMaster=auto` + `ControlPersist=60s`: the first command
//!   pays the connection cost, subsequent exec channels are cheap.
//! - `ControlPath` uses `%C` (hashed host) under a private runtime dir
//!   to stay within the Unix-socket path limit.
//! - `BatchMode=yes`: exec channels never prompt interactively.
//! - `ServerAliveInterval`/`CountMax`: never block on an external
//!   process without a kill path.
//! - Deliberately **no** `ConnectTimeout`: with MagicDNS A+AAAA records
//!   it stalls the IPv6→IPv4 fallback on macOS (ARCHITECTURE.md,
//!   "Timeouts"); the `ServerAlive*` keepalives bound the hang instead.
//! - No `-t`/`-tt` anywhere: pipes only, since this is not a
//!   shell-in-a-shell.

use std::env::var_os;
use std::ffi::OsString;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;

use async_trait::async_trait;
use tokio::process::Command;

use super::{Connection, ExecOutput, ExecStream, Host, Transport, TransportError, remote_command};

pub struct OpenSshTransport {
    runtime_dir: PathBuf,
    extra_options: Vec<String>,
}

impl OpenSshTransport {
    /// Control sockets go to `$XDG_RUNTIME_DIR/tntmux`, falling back to
    /// `~/.cache/tntmux/ssh`; the directory is made mode 0700.
    pub fn new() -> std::io::Result<Self> {
        let dir = socket_dir(var_os("XDG_RUNTIME_DIR"), var_os("HOME"))?;
        Self::with_runtime_dir(dir)
    }

    /// Explicit socket directory, used by tests (fresh dir = provably
    /// cold ControlMaster). It is made mode 0700, even when it exists.
    pub fn with_runtime_dir(runtime_dir: PathBuf) -> std::io::Result<Self> {
        use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
        let mut builder = std::fs::DirBuilder::new();
        builder.recursive(true).mode(0o700);
        builder.create(&runtime_dir)?;
        std::fs::set_permissions(&runtime_dir, std::fs::Permissions::from_mode(0o700))?;
        Ok(Self {
            runtime_dir,
            extra_options: Vec::new(),
        })
    }

    /// Append raw ssh arguments (for example, `-o Port=2222`) to every
    /// invocation this transport makes, after the base option set.
    /// Test-harness support (sshd-in-Docker targets); not used on
    /// default user paths.
    pub fn with_extra_ssh_options(mut self, options: Vec<String>) -> Self {
        self.extra_options = options;
        self
    }

    pub fn runtime_dir(&self) -> &Path {
        &self.runtime_dir
    }
}

/// [`OpenSshTransport::new`]'s socket directory, from `$XDG_RUNTIME_DIR` and `$HOME`. The fallback
/// is a folder of its own inside the build cache's folder, which may be group-writable.
fn socket_dir(runtime: Option<OsString>, home: Option<OsString>) -> std::io::Result<PathBuf> {
    match (runtime, home) {
        (Some(runtime), _) => Ok(PathBuf::from(runtime).join("tntmux")),
        (None, Some(home)) => Ok(PathBuf::from(home).join(".cache/tntmux/ssh")),
        (None, None) => Err(std::io::Error::other(
            "neither XDG_RUNTIME_DIR nor HOME is set",
        )),
    }
}

/// The option set every ssh invocation this transport makes starts with:
/// never prompt, multiplex over a ControlMaster, and always keep a kill
/// path (`ServerAlive*`). No `ConnectTimeout`, as the module docs explain
/// (macOS MagicDNS AAAA stall).
fn base_ssh_options(control_path: &Path) -> Vec<String> {
    vec![
        "-o".into(),
        "BatchMode=yes".into(),
        "-o".into(),
        "ControlMaster=auto".into(),
        "-o".into(),
        "ControlPersist=60s".into(),
        "-o".into(),
        format!("ControlPath={}", control_path.display()),
        "-o".into(),
        "ServerAliveInterval=15".into(),
        "-o".into(),
        "ServerAliveCountMax=3".into(),
    ]
}

#[async_trait]
impl Transport for OpenSshTransport {
    async fn connect(&self, host: &Host) -> Result<Arc<dyn Connection>, TransportError> {
        // The master is established lazily by ControlMaster=auto on the
        // first channel; a handle is just addressing.
        Ok(Arc::new(self.connection(&host.name)))
    }
}

impl OpenSshTransport {
    fn connection(&self, host: &str) -> OpenSshConnection {
        OpenSshConnection {
            host: host.to_string(),
            control_path: self.runtime_dir.join("cm-%C"),
            extra_options: self.extra_options.clone(),
        }
    }
}

struct OpenSshConnection {
    host: String,
    control_path: PathBuf,
    extra_options: Vec<String>,
}

impl OpenSshConnection {
    fn ssh_command(&self, argv: &[String]) -> Command {
        let mut cmd = Command::new("ssh");
        cmd.args(base_ssh_options(&self.control_path))
            .args(&self.extra_options)
            .arg("--")
            .arg(&self.host)
            .arg(remote_command(argv));
        cmd
    }
}

#[async_trait]
impl Connection for OpenSshConnection {
    async fn exec(&self, argv: &[String]) -> Result<ExecOutput, TransportError> {
        let out = self
            .ssh_command(argv)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .output()
            .await?;
        Ok(ExecOutput {
            exit_code: out.status.code(),
            stdout: out.stdout,
            stderr: out.stderr,
        })
    }

    async fn open_stream(&self, argv: &[String]) -> Result<ExecStream, TransportError> {
        let mut child = self
            .ssh_command(argv)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true)
            .spawn()?;
        let stdin = child.stdin.take().expect("stdin was piped");
        let stdout = child.stdout.take().expect("stdout was piped");
        let stderr = child.stderr.take().expect("stderr was piped");
        Ok(ExecStream::from_child(stdin, stdout, stderr, child))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn control_sockets_go_under_the_runtime_dir_else_the_home_cache() {
        let dir = |runtime: Option<&str>, home: Option<&str>| {
            socket_dir(runtime.map(Into::into), home.map(Into::into))
        };
        assert_eq!(
            dir(Some("/run/user/7"), Some("/home/a")).unwrap(),
            Path::new("/run/user/7/tntmux")
        );
        assert_eq!(
            dir(None, Some("/home/a")).unwrap(),
            Path::new("/home/a/.cache/tntmux/ssh")
        );
        assert!(dir(None, None).is_err());
    }

    #[test]
    fn an_existing_socket_directory_is_made_private() {
        use std::os::unix::fs::PermissionsExt;
        let dir = std::env::temp_dir().join(format!("tntmux-openssh-mode-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::set_permissions(&dir, std::fs::Permissions::from_mode(0o775)).unwrap();
        OpenSshTransport::with_runtime_dir(dir.clone()).unwrap();
        let mode = std::fs::metadata(&dir).unwrap().permissions().mode();
        std::fs::remove_dir_all(&dir).unwrap();
        assert_eq!(mode & 0o777, 0o700);
    }

    #[test]
    fn an_exec_channel_runs_ssh_with_the_shared_options_then_the_extra_ones() {
        let dir = std::env::temp_dir().join(format!("tntmux-openssh-test-{}", std::process::id()));
        let transport = OpenSshTransport::with_runtime_dir(dir.clone())
            .unwrap()
            .with_extra_ssh_options(vec!["-o".into(), "Port=2222".into()]);
        assert_eq!(transport.runtime_dir(), dir.as_path());
        let connection = transport.connection("alpha");
        let command = connection.ssh_command(&["tmux".into(), "attach".into()]);
        let command = command.as_std();
        assert_eq!(command.get_program(), "ssh");
        let argv: Vec<String> = command
            .get_args()
            .map(|arg| arg.to_string_lossy().into_owned())
            .collect();
        let control = format!("ControlPath={}", dir.join("cm-%C").display());
        assert_eq!(&argv[..2], ["-o", "BatchMode=yes"]);
        assert!(argv.contains(&control), "{argv:?}");
        assert!(!argv.iter().any(|arg| arg.starts_with("-t")), "{argv:?}");
        assert_eq!(
            argv[argv.len() - 5..],
            [
                "-o".to_string(),
                "Port=2222".into(),
                "--".into(),
                "alpha".into(),
                remote_command(&["tmux".into(), "attach".into()]),
            ]
        );
        std::fs::remove_dir_all(dir).unwrap();
    }
}
