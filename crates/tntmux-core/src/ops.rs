//! Typed one-shot tmux operations shared by the session client, FFI, and tests.

use std::sync::Arc;

use crate::client::CoreError;
use crate::control::frame::{SessionId, WindowId};
use crate::failure::{
    InvalidArgument, ProtocolFailure, Rejection, RemoteFailure, RetryClass, classify_failure,
    remote_retry, transport_retry,
};
use crate::transport::{Connection, ExecOutput, TransportError};

/// Generation identity: numeric tmux IDs alone are reused after server restart.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SessionIdentity {
    pub server_pid: u64,
    pub server_started: u64,
    pub session_created: u64,
}

/// One tmux session from machine-readable `list-sessions` output.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionInfo {
    pub id: SessionId,
    pub name: Vec<u8>,
    pub windows: u32,
    pub attached: u32,
    pub created: u64,
    pub identity: SessionIdentity,
}

#[derive(Debug)]
pub enum ListSessionsError {
    Transport(TransportError),
    Remote {
        failure: RemoteFailure,
        exit_code: Option<i32>,
        stderr: Vec<u8>,
    },
    Malformed {
        line: Vec<u8>,
    },
}

impl std::fmt::Display for ListSessionsError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Transport(error) => write!(f, "{error}"),
            Self::Remote {
                failure,
                exit_code,
                stderr,
            } => write!(
                f,
                "remote tmux failure ({failure:?}, exit {exit_code:?}): {}",
                String::from_utf8_lossy(stderr).trim()
            ),
            Self::Malformed { line } => write!(
                f,
                "malformed list-sessions row: {}",
                String::from_utf8_lossy(line)
            ),
        }
    }
}

impl std::error::Error for ListSessionsError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Transport(source) => Some(source),
            Self::Remote { .. } | Self::Malformed { .. } => None,
        }
    }
}

impl ListSessionsError {
    pub fn retry_class(&self) -> RetryClass {
        match self {
            Self::Transport(error) => transport_retry(error),
            Self::Remote { failure, .. } => remote_retry(failure),
            Self::Malformed { .. } => RetryClass::Transient,
        }
    }
}

impl From<TransportError> for ListSessionsError {
    fn from(value: TransportError) -> Self {
        Self::Transport(value)
    }
}

/// List sessions on one tmux server. `socket_name == None` selects the
/// default socket. `-u` makes tmux's machine output UTF-8 independent
/// of the remote login environment.
pub async fn list_sessions(
    connection: &Arc<dyn Connection>,
    socket_name: Option<&str>,
) -> Result<Vec<SessionInfo>, ListSessionsError> {
    let mut argv = vec!["tmux".to_string(), "-u".to_string()];
    if let Some(socket) = socket_name.filter(|value| !value.is_empty()) {
        argv.extend(["-L".to_string(), socket.to_string()]);
    }
    argv.extend([
        "list-sessions".to_string(),
        "-F".to_string(),
        "#{session_id}\t#{session_windows}\t#{session_attached}\t#{session_created}\t#{pid}\t#{start_time}\t#{session_name}"
            .to_string(),
    ]);

    let output = connection.exec(&argv).await?;
    if !output.success() {
        let failure = classify_remote("list-sessions", &output, true);
        return Err(ListSessionsError::Remote {
            failure,
            exit_code: output.exit_code,
            stderr: output.stderr,
        });
    }

    output
        .stdout
        .split(|byte| *byte == b'\n')
        .filter(|line| !line.is_empty())
        .map(parse_session)
        .collect()
}

fn parse_session(line: &[u8]) -> Result<SessionInfo, ListSessionsError> {
    let malformed = || ListSessionsError::Malformed {
        line: line.to_vec(),
    };
    let mut fields = line.splitn(7, |byte| *byte == b'\t');
    let id = parse_prefixed_u64(fields.next().ok_or_else(malformed)?, b'$')
        .map(SessionId)
        .ok_or_else(malformed)?;
    let windows = parse_u64(fields.next().ok_or_else(malformed)?)
        .and_then(|value| u32::try_from(value).ok())
        .ok_or_else(malformed)?;
    let attached = parse_u64(fields.next().ok_or_else(malformed)?)
        .and_then(|value| u32::try_from(value).ok())
        .ok_or_else(malformed)?;
    let created = parse_u64(fields.next().ok_or_else(malformed)?).ok_or_else(malformed)?;
    let server_pid = parse_u64(fields.next().ok_or_else(malformed)?)
        .filter(|v| *v > 0)
        .ok_or_else(malformed)?;
    let server_started = parse_u64(fields.next().ok_or_else(malformed)?)
        .filter(|v| *v > 0)
        .ok_or_else(malformed)?;
    let name = fields.next().ok_or_else(malformed)?.to_vec();
    Ok(SessionInfo {
        id,
        name,
        windows,
        attached,
        created,
        identity: SessionIdentity {
            server_pid,
            server_started,
            session_created: created,
        },
    })
}

/// One tmux window from machine-readable `list-windows` output.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WindowInfo {
    pub id: WindowId,
    pub index: u32,
    pub name: Vec<u8>,
    pub active: bool,
}

/// A session and its windows from one server generation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionWindows {
    pub session: SessionInfo,
    pub windows: Vec<WindowInfo>,
}

/// A session or window created by an explicit user request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct CreatedTarget {
    pub session: SessionId,
    pub identity: SessionIdentity,
    pub window: WindowId,
    pub index: u32,
}

/// Longest session/window name accepted for explicit creation.
pub const MAX_TARGET_NAME: usize = 160;

/// Another attached client's usable window area, from `list-clients`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClientSize {
    pub name: Vec<u8>,
    pub columns: u32,
    pub rows: u32,
    pub activity: u64,
}

const SESSION_ROW: &str = "S\t#{session_id}\t#{session_windows}\t#{session_attached}\t#{session_created}\t#{pid}\t#{start_time}\t#{session_name}";
const WINDOW_ROW: &str =
    "W\t#{session_id}\t#{window_id}\t#{window_index}\t#{window_active}\t#{window_name}";
const CREATED_ROW: &str =
    "C\t#{session_id}\t#{session_created}\t#{pid}\t#{start_time}\t#{window_id}\t#{window_index}";
/// `#{status}` is the client's session option: `off`, `on` or 2–5 lines.
const CLIENT_ROW: &str = "K\t#{pid}\t#{start_time}\t#{client_activity}\t#{client_width}\t#{client_height}\t#{client_control_mode}\t#{status}\t#{client_flags}\t#{client_name}";

fn tmux_argv(socket_name: Option<&str>) -> Vec<String> {
    let mut argv = vec!["tmux".to_string(), "-u".to_string()];
    if let Some(socket) = socket_name.filter(|value| !value.is_empty()) {
        argv.extend(["-L".to_string(), socket.to_string()]);
    }
    argv
}

/// Sessions and all windows in one tmux invocation (one server
/// generation). Free text is always the last tab-separated field.
pub fn session_windows_argv(socket_name: Option<&str>) -> Vec<String> {
    let mut argv = tmux_argv(socket_name);
    argv.extend(
        [
            "list-sessions",
            "-F",
            SESSION_ROW,
            ";",
            "list-windows",
            "-a",
            "-F",
            WINDOW_ROW,
        ]
        .map(String::from),
    );
    argv
}

/// tmux expands formats in `-s`/`-n` names; `##` is a literal `#`.
/// tmux treats an argument ending in `;` as a command separator, silently
/// truncating the name, and rewrites `:`/`.` in session names.
pub(crate) fn literal_name(name: &str, session: bool) -> Result<String, CoreError> {
    let invalid = name.trim() != name
        || name.chars().count() > MAX_TARGET_NAME
        || name.chars().any(char::is_control)
        || name.ends_with(';')
        || (session && (name.is_empty() || name.contains([':', '.'])));
    if invalid {
        return Err(CoreError::InvalidArgument(InvalidArgument::Name));
    }
    Ok(name.replace('#', "##"))
}

pub fn new_session_argv(socket_name: Option<&str>, name: &str) -> Result<Vec<String>, CoreError> {
    let name = literal_name(name, true)?;
    let mut argv = tmux_argv(socket_name);
    argv.extend(["new-session", "-d", "-P", "-F", CREATED_ROW, "-s"].map(String::from));
    argv.push(name);
    Ok(argv)
}

pub fn new_window_argv(
    socket_name: Option<&str>,
    session: SessionId,
    name: Option<&str>,
) -> Result<Vec<String>, CoreError> {
    let name = name.map(|value| literal_name(value, false)).transpose()?;
    let mut argv = tmux_argv(socket_name);
    argv.extend(["new-window", "-d", "-P", "-F", CREATED_ROW, "-t"].map(String::from));
    argv.push(format!("${}:", session.0));
    if let Some(name) = name.filter(|value| !value.is_empty()) {
        argv.extend(["-n".to_string(), name]);
    }
    Ok(argv)
}

pub fn list_clients_argv(socket_name: Option<&str>) -> Vec<String> {
    let mut argv = tmux_argv(socket_name);
    argv.extend(["list-clients", "-F", CLIENT_ROW].map(String::from));
    argv
}

struct ClientRow {
    server_pid: u64,
    server_started: u64,
    /// A control client that never drives sizes (TNTmux's own), or a suspended one.
    excluded: bool,
    size: ClientSize,
}

/// One client row, or `None` for a row that cannot describe a usable client.
fn parse_client(line: &[u8]) -> Option<ClientRow> {
    // A control client that has not published a size reports empty dimensions.
    let dimension = |bytes: &[u8]| match bytes {
        b"" => Some(0),
        bytes => u32::try_from(parse_u64(bytes)?).ok(),
    };
    let parsed = || {
        let mut fields = line.splitn(10, |byte| *byte == b'\t');
        (fields.next()? == b"K").then_some(())?;
        let server_pid = parse_u64(fields.next()?)?;
        let server_started = parse_u64(fields.next()?)?;
        let activity = parse_u64(fields.next()?)?;
        let columns = dimension(fields.next()?)?;
        let height = dimension(fields.next()?)?;
        let control = match fields.next()? {
            b"0" => false,
            b"1" => true,
            _ => return None,
        };
        let status = match fields.next()? {
            b"off" => 0,
            b"on" => 1,
            lines => u32::try_from(parse_u64(lines).filter(|n| (2..=5).contains(n))?).ok()?,
        };
        let flags: Vec<&[u8]> = fields.next()?.split(|byte| *byte == b',').collect();
        let name = fields.next()?.to_vec();
        // tmux 3.2a may lack `client_flags`: then every control client counts as `ours`.
        let ours =
            control && (flags == [b"".as_slice()] || flags.contains(&b"ignore-size".as_slice()));
        Some(ClientRow {
            server_pid,
            server_started,
            excluded: ours || flags.contains(&b"suspended".as_slice()),
            size: ClientSize {
                name,
                columns,
                // Control clients draw no status line.
                rows: height.saturating_sub(if control { 0 } else { status }),
                activity,
            },
        })
    };
    parsed()
}

/// Other attached clients' window areas on one server generation, most
/// recently active first. TNTmux's own control clients (`ignore-size`),
/// suspended or sizeless clients (tmux reports no height for control clients)
/// and unreadable rows never count; a replaced or stopped server is
/// [`CoreError::TargetChanged`].
pub async fn list_other_client_sizes(
    exec: impl AsyncFn(Vec<String>) -> Result<ExecOutput, CoreError>,
    socket_name: Option<&str>,
    server_pid: u64,
    server_started: u64,
) -> Result<Vec<ClientSize>, CoreError> {
    let output = exec(list_clients_argv(socket_name)).await?;
    if !output.success() {
        return Err(match remote("list-clients", output, false) {
            CoreError::Remote {
                failure: RemoteFailure::NoServer,
                ..
            } => CoreError::TargetChanged,
            error => error,
        });
    }
    let rows: Vec<ClientRow> = output
        .stdout
        .split(|byte| *byte == b'\n')
        .filter_map(parse_client)
        .collect();
    if rows
        .iter()
        .any(|row| row.server_pid != server_pid || row.server_started != server_started)
    {
        return Err(CoreError::TargetChanged);
    }
    let mut sizes: Vec<ClientSize> = rows
        .into_iter()
        .filter(|row| !row.excluded && row.size.columns >= 2 && row.size.rows >= 2)
        .map(|row| row.size)
        .collect();
    sizes.sort_by(|a, b| {
        b.activity
            .cmp(&a.activity)
            .then_with(|| a.name.cmp(&b.name))
    });
    Ok(sizes)
}

pub fn kill_window_argv(socket_name: Option<&str>, window: WindowId) -> Vec<String> {
    let mut argv = tmux_argv(socket_name);
    argv.extend([
        "kill-window".to_string(),
        "-t".to_string(),
        format!("@{}", window.0),
    ]);
    argv
}

fn classify_remote(
    operation: &'static str,
    output: &ExecOutput,
    empty_when_no_server: bool,
) -> RemoteFailure {
    let failure = classify_failure(output.exit_code, &output.stderr);
    if !(empty_when_no_server && failure == RemoteFailure::NoServer) {
        crate::diagnostics::remote_exit(
            operation,
            Some(&failure),
            output.exit_code,
            !output.stderr.is_empty(),
        );
    }
    failure
}

fn remote(operation: &'static str, output: ExecOutput, empty_when_no_server: bool) -> CoreError {
    CoreError::Remote {
        failure: classify_remote(operation, &output, empty_when_no_server),
        exit_code: output.exit_code,
        stderr: output.stderr,
    }
}

fn malformed(line: &[u8]) -> CoreError {
    CoreError::Protocol(ProtocolFailure::MalformedTargetRow(line.to_vec()))
}

/// Parse tagged `S`/`W` rows. Windows of sessions missing from the
/// session rows (a race inside one invocation) are dropped. tmux does not
/// escape a newline in a name given at creation: the untagged remainder is
/// skipped (that name keeps its first line) and a malformed window row is
/// dropped, so one odd window never hides a host's sessions. A name that
/// embeds a forged row can only add a phantom entry from the user's own server.
pub fn parse_session_windows(stdout: &[u8]) -> Result<Vec<SessionWindows>, CoreError> {
    let mut sessions: Vec<SessionWindows> = Vec::new();
    let mut windows: Vec<(SessionId, WindowInfo)> = Vec::new();
    for line in stdout
        .split(|byte| *byte == b'\n')
        .filter(|line| !line.is_empty())
    {
        if let Some(row) = line.strip_prefix(b"S\t") {
            let session = parse_session(row).map_err(|_| malformed(line))?;
            sessions.push(SessionWindows {
                session,
                windows: Vec::new(),
            });
        } else if let Some(window) = line.strip_prefix(b"W\t").and_then(parse_window) {
            windows.push(window);
        }
    }
    for (session, window) in windows {
        if let Some(entry) = sessions
            .iter_mut()
            .find(|entry| entry.session.id == session)
        {
            entry.windows.push(window);
        }
    }
    Ok(sessions)
}

fn parse_window(row: &[u8]) -> Option<(SessionId, WindowInfo)> {
    let mut fields = row.splitn(5, |byte| *byte == b'\t');
    let session = SessionId(parse_prefixed_u64(fields.next()?, b'$')?);
    let id = WindowId(parse_prefixed_u64(fields.next()?, b'@')?);
    let index = u32::try_from(parse_u64(fields.next()?)?).ok()?;
    let active = match fields.next()? {
        b"1" => true,
        b"0" => false,
        _ => return None,
    };
    let name = fields.next()?.to_vec();
    Some((
        session,
        WindowInfo {
            id,
            index,
            name,
            active,
        },
    ))
}

fn parse_created(stdout: &[u8]) -> Result<CreatedTarget, CoreError> {
    // User hooks (after-new-window, …) may print after the -P row.
    let line = stdout
        .split(|byte| *byte == b'\n')
        .find(|line| line.starts_with(b"C\t"))
        .unwrap_or(stdout);
    let parsed = || {
        let mut fields = line.strip_prefix(b"C\t")?.split(|byte| *byte == b'\t');
        let session = SessionId(parse_prefixed_u64(fields.next()?, b'$')?);
        let session_created = parse_u64(fields.next()?)?;
        let server_pid = parse_u64(fields.next()?).filter(|value| *value > 0)?;
        let server_started = parse_u64(fields.next()?).filter(|value| *value > 0)?;
        let window = WindowId(parse_prefixed_u64(fields.next()?, b'@')?);
        let index = u32::try_from(parse_u64(fields.next()?)?).ok()?;
        fields.next().is_none().then_some(CreatedTarget {
            session,
            identity: SessionIdentity {
                server_pid,
                server_started,
                session_created,
            },
            window,
            index,
        })
    };
    parsed().ok_or_else(|| malformed(line))
}

/// List sessions with their windows. No server is an empty list.
pub async fn list_session_windows(
    exec: impl AsyncFn(Vec<String>) -> Result<ExecOutput, CoreError>,
    socket_name: Option<&str>,
) -> Result<Vec<SessionWindows>, CoreError> {
    let output = exec(session_windows_argv(socket_name)).await?;
    if !output.success() {
        let error = remote("list-session-windows", output, true);
        return match error {
            CoreError::Remote {
                failure: RemoteFailure::NoServer,
                ..
            } => Ok(Vec::new()),
            error => Err(error),
        };
    }
    parse_session_windows(&output.stdout)
}

/// Create a detached named session (starting the server if needed).
pub async fn new_session(
    exec: impl AsyncFn(Vec<String>) -> Result<ExecOutput, CoreError>,
    socket_name: Option<&str>,
    name: &str,
) -> Result<CreatedTarget, CoreError> {
    let output = exec(new_session_argv(socket_name, name)?).await?;
    if !output.success() {
        return Err(remote("new-session", output, false));
    }
    parse_created(&output.stdout)
}

/// Create a detached window in one listed session generation. tmux
/// targets have no generation, so the reply is checked afterwards and
/// a window created in a replacement server/session is removed again.
pub async fn new_window(
    exec: impl AsyncFn(Vec<String>) -> Result<ExecOutput, CoreError>,
    socket_name: Option<&str>,
    session: SessionId,
    expected: SessionIdentity,
    name: Option<&str>,
) -> Result<CreatedTarget, CoreError> {
    let output = exec(new_window_argv(socket_name, session, name)?).await?;
    if !output.success() {
        return Err(remote("new-window", output, false));
    }
    let created = parse_created(&output.stdout)?;
    if created.session != session || created.identity != expected {
        let removed = match exec(kill_window_argv(socket_name, created.window)).await {
            Ok(output) if output.success() => true,
            Ok(output) => {
                classify_remote("kill-replacement-window", &output, false);
                false
            }
            Err(_) => false,
        };
        return Err(if removed {
            CoreError::TargetChanged
        } else {
            CoreError::Rejected(Rejection::ReplacementWindowNotRemoved)
        });
    }
    Ok(created)
}

fn parse_prefixed_u64(bytes: &[u8], prefix: u8) -> Option<u64> {
    parse_u64(bytes.strip_prefix(&[prefix])?)
}

fn parse_u64(bytes: &[u8]) -> Option<u64> {
    if bytes.is_empty() || !bytes.iter().all(u8::is_ascii_digit) {
        return None;
    }
    std::str::from_utf8(bytes).ok()?.parse().ok()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_machine_rows_and_keeps_tabs_in_name() {
        let parsed = parse_session(b"$17\t3\t2\t1700000000\t123\t1699999999\todd\tname").unwrap();
        assert_eq!(parsed.id, SessionId(17));
        assert_eq!(parsed.windows, 3);
        assert_eq!(parsed.attached, 2);
        assert_eq!(parsed.created, 1_700_000_000);
        assert_eq!(parsed.name, b"odd\tname");
        assert_eq!(parsed.identity.server_pid, 123);
        assert_eq!(parsed.identity.server_started, 1_699_999_999);
    }

    fn ok(stdout: &[u8]) -> ExecOutput {
        ExecOutput {
            exit_code: Some(0),
            stdout: stdout.to_vec(),
            stderr: Vec::new(),
        }
    }

    fn failed(stderr: &[u8]) -> ExecOutput {
        ExecOutput {
            exit_code: Some(1),
            stdout: Vec::new(),
            stderr: stderr.to_vec(),
        }
    }

    /// Records each argv and replays queued outputs in order.
    struct Script {
        calls: std::cell::RefCell<Vec<Vec<String>>>,
        outputs: std::cell::RefCell<std::collections::VecDeque<Result<ExecOutput, CoreError>>>,
    }

    impl Script {
        fn new(outputs: Vec<Result<ExecOutput, CoreError>>) -> Self {
            Script {
                calls: Default::default(),
                outputs: std::cell::RefCell::new(outputs.into()),
            }
        }

        async fn exec(&self, argv: Vec<String>) -> Result<ExecOutput, CoreError> {
            self.calls.borrow_mut().push(argv);
            self.outputs
                .borrow_mut()
                .pop_front()
                .expect("unexpected exec")
        }
    }

    const IDENTITY: SessionIdentity = SessionIdentity {
        server_pid: 123,
        server_started: 1_699_999_999,
        session_created: 1_700_000_000,
    };

    #[test]
    fn target_argv_separates_commands_escapes_formats_and_selects_sockets() {
        assert_eq!(
            session_windows_argv(Some("")),
            [
                "tmux",
                "-u",
                "list-sessions",
                "-F",
                SESSION_ROW,
                ";",
                "list-windows",
                "-a",
                "-F",
                WINDOW_ROW
            ]
        );
        assert_eq!(
            &session_windows_argv(Some("work"))[..4],
            ["tmux", "-u", "-L", "work"]
        );
        let session = new_session_argv(None, "it's #{pid} #(true) é").unwrap();
        assert_eq!(&session[2..6], ["new-session", "-d", "-P", "-F"]);
        assert_eq!(session[6], CREATED_ROW);
        assert_eq!(&session[7..], ["-s", "it's ##{pid} ##(true) é"]);
        assert_eq!(
            &new_window_argv(Some("s"), SessionId(4), Some("a #b")).unwrap()[4..],
            [
                "new-window",
                "-d",
                "-P",
                "-F",
                CREATED_ROW,
                "-t",
                "$4:",
                "-n",
                "a ##b"
            ]
        );
        assert_eq!(
            new_window_argv(None, SessionId(4), Some(""))
                .unwrap()
                .last()
                .unwrap(),
            "$4:"
        );
        assert_eq!(
            new_window_argv(None, SessionId(4), None)
                .unwrap()
                .last()
                .unwrap(),
            "$4:"
        );
        assert_eq!(
            kill_window_argv(None, WindowId(9)),
            ["tmux", "-u", "kill-window", "-t", "@9"]
        );
    }

    #[test]
    fn creation_rejects_names_tmux_would_rewrite_or_that_are_not_display_safe() {
        let long = "x".repeat(MAX_TARGET_NAME + 1);
        for name in [
            "",
            " lead",
            "trail ",
            "a:b",
            "a.b",
            "tab\tname",
            "line\n",
            "end;",
            ";",
            "x\\;",
            &long,
        ] {
            assert!(
                matches!(
                    new_session_argv(None, name),
                    Err(CoreError::InvalidArgument(InvalidArgument::Name))
                ),
                "{name:?}"
            );
        }
        assert!(new_session_argv(None, &"é".repeat(MAX_TARGET_NAME)).is_ok());
        // Window names may contain ':'/'.'; tmux only rewrites session names.
        assert!(new_window_argv(None, SessionId(1), Some("a:b.c; d")).is_ok());
        for name in [" lead", "nl\n", "logs;", &long] {
            assert!(matches!(
                new_window_argv(None, SessionId(1), Some(name)),
                Err(CoreError::InvalidArgument(InvalidArgument::Name))
            ));
        }
    }

    #[test]
    fn tagged_rows_group_windows_and_keep_tabs_in_free_text() {
        let parsed = parse_session_windows(
            b"S\t$1\t2\t0\t1700000000\t123\t1699999999\tmain\tdev\n\
              S\t$2\t1\t1\t1700000001\t123\t1699999999\tother\n\
              W\t$1\t@3\t0\t0\tshell\n\
              W\t$9\t@8\t0\t1\tvanished\n\
              W\t$1\t@5\t2\t1\tvim\tsrc\n\
              W\t$2\t@4\t1\t1\t\n",
        )
        .unwrap();
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].session.name, b"main\tdev");
        assert_eq!(
            parsed[0].windows,
            [
                WindowInfo {
                    id: WindowId(3),
                    index: 0,
                    name: b"shell".to_vec(),
                    active: false
                },
                WindowInfo {
                    id: WindowId(5),
                    index: 2,
                    name: b"vim\tsrc".to_vec(),
                    active: true
                },
            ]
        );
        assert_eq!(
            parsed[1].windows,
            [WindowInfo {
                id: WindowId(4),
                index: 1,
                name: Vec::new(),
                active: true
            }]
        );
        assert!(parse_session_windows(b"").unwrap().is_empty());
    }

    #[test]
    fn malformed_session_and_created_rows_fail_while_odd_window_lines_are_skipped() {
        let session = b"S\t$1\t1\t0\t1700000000\t123\t1699999999\tmain\n";
        for stdout in [&b"S\t$1\t2\n"[..], b"S\tx\t1\t0\t1\t2\t3\tname\n"] {
            assert!(
                matches!(parse_session_windows(stdout), Err(CoreError::Protocol(_))),
                "{}",
                String::from_utf8_lossy(stdout)
            );
        }
        // A newline in a window name, unknown lines, and bad window rows never
        // hide the host's sessions; the good window is kept.
        for odd in [
            &b"W\t$1\t@3\t0\t1\ta\nb\n"[..],
            b"X\tfoo\n",
            b"W\t1\t@3\t0\t0\tname\n",
            b"W\t$1\t3\t0\t0\tname\n",
            b"W\t$1\t@3\tx\t0\tname\n",
            b"W\t$1\t@3\t4294967296\t0\tname\n",
            b"W\t$1\t@3\t0\t2\tname\n",
            b"W\t$1\t@3\t0\t1\n",
        ] {
            let stdout = [&session[..], odd, b"W\t$1\t@9\t1\t0\tkept\n"].concat();
            let parsed = parse_session_windows(&stdout).unwrap();
            assert_eq!(parsed.len(), 1, "{}", String::from_utf8_lossy(odd));
            assert_eq!(parsed[0].windows.last().unwrap().name, b"kept");
        }
        let newline =
            parse_session_windows(&[&session[..], b"W\t$1\t@3\t0\t1\ta\nb\n"].concat()).unwrap();
        assert_eq!(newline[0].windows[0].name, b"a");
        for stdout in [
            &b"C\t$1\t1700000000\t123\t1699999999\t@2\n"[..],
            b"C\t$1\t1700000000\t0\t1699999999\t@2\t0\n",
            b"C\t$1\t1700000000\t123\t0\t@2\t0\n",
            b"C\t$1\t1700000000\t123\t1699999999\t@2\t0\textra\n",
            b"$1\t1700000000\t123\t1699999999\t@2\t0\n",
            b"C\t1\t1700000000\t123\t1699999999\t@2\t0\n",
            b"C\t$1\tx\t123\t1699999999\t@2\t0\n",
            b"C\t$1\t1700000000\t123\t1699999999\t2\t0\n",
            b"C\t$1\t1700000000\t123\t1699999999\t@2\tx\n",
            b"hook output only\n",
        ] {
            assert!(matches!(parse_created(stdout), Err(CoreError::Protocol(_))));
        }
        // after-new-window/session hooks may print around the -P row.
        let hooked =
            parse_created(b"hook before\nC\t$1\t1700000000\t123\t1699999999\t@2\t0\nhook after\n")
                .unwrap();
        assert_eq!((hooked.session, hooked.window), (SessionId(1), WindowId(2)));
    }

    #[tokio::test]
    async fn listing_maps_no_server_to_empty_and_keeps_other_failures() {
        let script = Script::new(vec![
            Ok(failed(b"no server running on /tmp/tmux-1/default")),
            Ok(failed(
                b"error connecting to /tmp/x (No such file or directory)",
            )),
            Ok(failed(b"permission denied by policy")),
            Err(CoreError::Closed),
            Ok(ok(
                b"S\t$1\t1\t0\t1700000000\t123\t1699999999\tmain\nW\t$1\t@3\t0\t1\tsh\n",
            )),
        ]);
        let exec = async |argv| script.exec(argv).await;
        assert!(list_session_windows(&exec, None).await.unwrap().is_empty());
        assert!(list_session_windows(&exec, None).await.unwrap().is_empty());
        assert!(matches!(
            list_session_windows(&exec, None).await,
            Err(CoreError::Remote {
                failure: RemoteFailure::Other,
                ..
            })
        ));
        assert!(matches!(
            list_session_windows(&exec, None).await,
            Err(CoreError::Closed)
        ));
        let listed = list_session_windows(&exec, Some("work")).await.unwrap();
        assert_eq!(listed[0].session.identity, IDENTITY);
        assert_eq!(listed[0].windows[0].id, WindowId(3));
        assert_eq!(script.calls.borrow()[4], session_windows_argv(Some("work")));
    }

    #[tokio::test]
    async fn other_clients_exclude_ours_and_suspended_subtract_status_lines_and_check_the_server() {
        let rows = concat!(
            "K\t123\t1699999999\t50\t120\t41\t0\ton\tattached,focused,UTF-8\t/dev/pts/3\n",
            "K\t123\t1699999999\t90\t200\t52\t0\t2\tattached\t/dev/pts/9\n",
            "K\t123\t1699999999\t90\t80\t24\t0\toff\tattached\t/dev/pts/1\n",
            // TNTmux's own control client, and one where tmux lacks client_flags.
            "K\t123\t1699999999\t99\t80\t24\t1\ton\tattached,control-mode,ignore-size\tclient-7\n",
            "K\t123\t1699999999\t99\t80\t24\t1\ton\t\tclient-8\n",
            // Another control client (iTerm2) does drive sizes; a suspended one does not.
            "K\t123\t1699999999\t10\t150\t40\t1\ton\tattached,control-mode\tclient-9\n",
            "K\t123\t1699999999\t95\t90\t30\t0\ton\tattached,suspended\t/dev/pts/4\n",
            "K\t123\t1699999999\t95\t1\t30\t0\toff\tattached\t/dev/pts/5\n",
        );
        let script = Script::new(vec![
            Ok(ok(rows.as_bytes())),
            Ok(ok(
                b"K\t124\t1699999999\t1\t80\t24\t0\ton\tattached\t/dev/pts/1\n",
            )),
            Ok(failed(b"no server running on /tmp/tmux-1/default")),
            Ok(ok(
                b"K\t123\t1699999999\t1\t80\t24\t0\t6\tattached\t/dev/pts/1\n",
            )),
            Ok(failed(b"permission denied by policy")),
            Ok(ok(b"")),
        ]);
        let exec = async |argv| script.exec(argv).await;
        let sizes = list_other_client_sizes(&exec, Some("work"), 123, 1699999999)
            .await
            .unwrap();
        let size = |name: &str, columns, rows, activity| ClientSize {
            name: name.as_bytes().to_vec(),
            columns,
            rows,
            activity,
        };
        assert_eq!(
            sizes,
            [
                size("/dev/pts/1", 80, 24, 90),
                size("/dev/pts/9", 200, 50, 90),
                size("/dev/pts/3", 120, 40, 50),
                size("client-9", 150, 40, 10),
            ]
        );
        assert_eq!(
            script.calls.borrow()[0],
            ["tmux", "-u", "-L", "work", "list-clients", "-F", CLIENT_ROW]
        );
        for _ in 0..2 {
            assert!(matches!(
                list_other_client_sizes(&exec, None, 123, 1699999999).await,
                Err(CoreError::TargetChanged)
            ));
        }
        assert!(
            list_other_client_sizes(&exec, None, 123, 1699999999)
                .await
                .unwrap()
                .is_empty(),
            "an unreadable row never counts"
        );
        assert!(matches!(
            list_other_client_sizes(&exec, None, 123, 1699999999).await,
            Err(CoreError::Remote {
                failure: RemoteFailure::Other,
                ..
            })
        ));
        assert!(
            list_other_client_sizes(&exec, None, 123, 1699999999)
                .await
                .unwrap()
                .is_empty()
        );
        for line in [
            b"X\t123\t1\t1\t80\t24\t0\ton\t\tname".as_slice(),
            b"K\t123\t1\t1\t80\t24\t2\ton\t\tname",
            b"K\t123\t1\t1\t80\t24\t0\tmaybe\t\tname",
            b"K\t123\t1\t1\t80\t24\t0\ton\t",
            b"K\t123\t1\t1\t99999999999\t24\t0\ton\t\tname",
        ] {
            assert!(parse_client(line).is_none(), "{line:?}");
        }
    }

    #[tokio::test]
    async fn creation_returns_generation_and_never_execs_invalid_names() {
        let script = Script::new(vec![
            Ok(ok(b"C\t$7\t1700000000\t123\t1699999999\t@11\t0\n")),
            Ok(failed(b"duplicate session: main")),
            Ok(ok(b"C\t$7\t1700000000\t123\t1699999999\t@12\t3")),
            Ok(failed(b"can't find session: $7")),
            Err(CoreError::Closed),
        ]);
        let exec = async |argv| script.exec(argv).await;
        assert!(matches!(
            new_session(&exec, None, "a:b").await,
            Err(CoreError::InvalidArgument(InvalidArgument::Name))
        ));
        assert!(matches!(
            new_window(&exec, None, SessionId(7), IDENTITY, Some(" x")).await,
            Err(CoreError::InvalidArgument(InvalidArgument::Name))
        ));
        assert!(script.calls.borrow().is_empty());
        let created = new_session(&exec, None, "main").await.unwrap();
        assert_eq!(
            created,
            CreatedTarget {
                session: SessionId(7),
                identity: IDENTITY,
                window: WindowId(11),
                index: 0
            }
        );
        assert!(matches!(
            new_session(&exec, None, "main").await,
            Err(CoreError::Remote {
                failure: RemoteFailure::Other,
                ..
            })
        ));
        let window = new_window(&exec, Some("s"), SessionId(7), IDENTITY, Some("logs"))
            .await
            .unwrap();
        assert_eq!((window.window, window.index), (WindowId(12), 3));
        assert!(matches!(
            new_window(&exec, None, SessionId(7), IDENTITY, None).await,
            Err(CoreError::Remote {
                failure: RemoteFailure::SessionNotFound { .. },
                ..
            })
        ));
        assert!(matches!(
            new_session(&exec, None, "x").await,
            Err(CoreError::Closed)
        ));
        assert_eq!(script.calls.borrow().len(), 5);
    }

    #[tokio::test]
    async fn window_in_a_replacement_generation_is_removed_and_reports_target_changed() {
        let script = Script::new(vec![
            Ok(ok(b"C\t$7\t1700000000\t999\t1699999999\t@12\t1\n")),
            Ok(ok(b"")),
            Ok(ok(b"C\t$8\t1700000000\t123\t1699999999\t@13\t1\n")),
            Ok(failed(b"can't find window: @13")),
            Ok(ok(b"C\t$7\t1700000005\t123\t1699999999\t@14\t1\n")),
            Err(CoreError::Closed),
        ]);
        let exec = async |argv| script.exec(argv).await;
        // Removed: the generation changed. Not removed: say so, a stray window may remain.
        for (window, removed) in [(12, true), (13, false), (14, false)] {
            let result = new_window(&exec, Some("s"), SessionId(7), IDENTITY, None).await;
            if removed {
                assert!(matches!(result, Err(CoreError::TargetChanged)));
            } else {
                assert!(matches!(
                    result,
                    Err(CoreError::Rejected(Rejection::ReplacementWindowNotRemoved))
                ));
            }
            assert_eq!(
                script.calls.borrow().last().unwrap(),
                &kill_window_argv(Some("s"), WindowId(window))
            );
        }
    }

    #[test]
    fn rejects_missing_overflowing_and_non_numeric_fields() {
        for line in [
            &b"$1\t2\t3\t4"[..],
            &b"1\t2\t3\t4\tname"[..],
            &b"$1\tx\t3\t4\tname"[..],
            &b"$1\t4294967296\t3\t4\tname"[..],
        ] {
            assert!(matches!(
                parse_session(line),
                Err(ListSessionsError::Malformed { .. })
            ));
        }
    }
}
