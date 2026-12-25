//! Remote-failure taxonomy: classify a failed remote exec into the
//! classes that ARCHITECTURE.md's "Remote commands" section lists, so
//! callers can attach the designed message/hint instead of leaking bare
//! ssh stderr.
//!
//! The classifier is pure over `(exit_code, stderr)`:
//! - OpenSSH reserves **exit 255** for its own failures, so ssh-level
//!   classes (reauth, auth, unreachable) are only considered there;
//!   everything else is the remote command's own exit status.
//! - **127** is the shell's command-not-found.
//! - tmux's two dead-server stderr shapes (verified against tmux 3.6:
//!   `no server running on <sock>` for a stale socket, `error
//!   connecting to <sock> (…)` for a missing one) both map to
//!   [`RemoteFailure::NoServer`].
//!
//! OpenSSH does not localize its messages and tmux's are stable, so
//! substring matching is sound.

use crate::transport::{CredentialError, TransportError};

/// Whether the same connection can be attempted again without user action.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RetryClass {
    Transient,
    NeedsUser,
    Fatal,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BusyReason {
    Sizing,
    Geometry,
    Lifecycle,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Deadline {
    Attach,
    Register,
    Request,
    ReleaseSizing,
    Lifecycle,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InvalidArgument {
    Name,
    Grid,
    DividerDisplacement,
    PaneSelection,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Rejection {
    LayoutChanged,
    LayoutUnavailable,
    UnzoomRequired,
    DividerGone,
    DividerNotResizable,
    DividerAtLimit,
    ScrollbarsEnabled,
    NotWindowOwner,
    GridNotApplied,
    OutputSelectionChanged,
    Command(Vec<u8>),
    Visibility(Vec<u8>),
    ReplacementWindowNotRemoved,
}

#[derive(Debug)]
pub enum ProtocolFailure {
    MalformedSessionRow(Vec<u8>),
    MalformedTargetRow(Vec<u8>),
    MissingAttachReply,
    MissingSessionIdentity,
    MissingPaneGeometry(u64),
    MissingInputModes,
    LifecycleUnconfirmed,
}

/// Failures from the control model, before they are translated by the actor.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ControlFailure {
    WindowGone,
    PaneGone,
    SessionGone,
    InvalidArgument(InvalidArgument),
    Rejected(Rejection),
    MissingInputModes,
}

pub(crate) fn transport_retry(error: &TransportError) -> RetryClass {
    match error {
        TransportError::ConnectionDead
        | TransportError::Unreachable { .. }
        | TransportError::Io(_)
        | TransportError::Backend(_) => RetryClass::Transient,
        TransportError::CredentialUnavailable {
            error: CredentialError::Busy,
            ..
        } => RetryClass::Transient,
        TransportError::CredentialUnavailable {
            error: CredentialError::Lost,
            ..
        }
        | TransportError::AuthFailed { .. }
        | TransportError::NoUser
        | TransportError::HostKeyUnknown { .. }
        | TransportError::HostKeyMismatch { .. }
        | TransportError::HostKeyRevoked { .. }
        | TransportError::HostKeySource(_)
        | TransportError::CheckReauth { .. } => RetryClass::NeedsUser,
    }
}

pub(crate) fn remote_retry(error: &RemoteFailure) -> RetryClass {
    match error {
        RemoteFailure::Unreachable | RemoteFailure::Other => RetryClass::Transient,
        RemoteFailure::AuthFailed
        | RemoteFailure::CheckReauth { .. }
        | RemoteFailure::NoServer
        | RemoteFailure::SessionNotFound { .. }
        | RemoteFailure::TmuxMissing
        | RemoteFailure::TmuxTooOld { .. } => RetryClass::NeedsUser,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RemoteFailure {
    /// Host offline, not in the tailnet, or blocked by ACL.
    Unreachable,
    /// Key rejected / host key verification failed under BatchMode.
    AuthFailed,
    /// Tailnet `check` rule wants a browser reauth; URL extracted.
    CheckReauth { url: String },
    /// No tmux server on the target socket.
    NoServer,
    /// `can't find session: <name>`.
    SessionNotFound { name: Option<String> },
    /// Remote shell knows no `tmux` (exit 127).
    TmuxMissing,
    /// Remote `tmux` is below [`MIN_TMUX_VERSION`] or reported no recognizable version.
    /// `found` carries only a formatted `"X.Y"` version, never raw stdout.
    TmuxTooOld { found: Option<String> },
    /// Unclassified remote exit. The command failure retains stderr for diagnostics.
    Other,
}

/// Classify a failed remote exec. Callers should only invoke this when
/// the exec did not succeed; classifying a success returns [`Other`].
///
/// [`Other`]: RemoteFailure::Other
pub fn classify_failure(exit_code: Option<i32>, stderr: &[u8]) -> RemoteFailure {
    let text = String::from_utf8_lossy(stderr);

    if exit_code == Some(255) {
        // ssh's own exit code: ssh-level classes take precedence even
        // if the banner happens to contain tmux-looking text.
        if let Some(url) = extract_reauth_url(&text) {
            return RemoteFailure::CheckReauth { url };
        }
        if text.contains("Permission denied")
            || text.contains("Host key verification failed")
            || text.contains("Too many authentication failures")
        {
            return RemoteFailure::AuthFailed;
        }
        if text.contains("Connection timed out")
            || text.contains("No route to host")
            || text.contains("Could not resolve hostname")
            || text.contains("Connection refused")
            || text.contains("Network is unreachable")
            || text.contains("Connection closed by")
            || text.contains("Connection reset by")
        {
            return RemoteFailure::Unreachable;
        }
        return RemoteFailure::Other;
    }

    if exit_code == Some(127) && (text.contains("command not found") || text.contains("not found"))
    {
        return RemoteFailure::TmuxMissing;
    }

    if let Some(rest) = text.split("can't find session").nth(1) {
        let name = rest
            .trim_start_matches(':')
            .lines()
            .next()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        return RemoteFailure::SessionNotFound { name };
    }
    if text.contains("no server running") || text.contains("error connecting to") {
        return RemoteFailure::NoServer;
    }

    RemoteFailure::Other
}

/// Tailscale SSH check mode prints a reauth prompt with a login URL;
/// surface the first URL found. Used on OpenSSH's exit-255 stderr and
/// on the russh path's server auth banner.
pub(crate) fn extract_reauth_url(text: &str) -> Option<String> {
    // Only treat a URL as a reauth prompt in a check-mode-shaped
    // message, not any URL that happens to pass through.
    let looks_like_reauth = text.contains("Tailscale SSH")
        || text.contains("check mode")
        || (text.contains("authenticate") && text.contains("visit"));
    if !looks_like_reauth {
        return None;
    }
    for scheme in ["https://", "http://"] {
        if let Some(pos) = text.find(scheme) {
            let url: String = text[pos..]
                .chars()
                .take_while(|c| !c.is_whitespace() && *c != '"' && *c != '\'')
                .collect();
            if url.len() > scheme.len() {
                return Some(url);
            }
        }
    }
    None
}

/// Hard floor for control-mode and subscription features: remote tmux must be at least 3.2.
pub const MIN_TMUX_VERSION: (u32, u32) = (3, 2);

/// Parses `tmux -V` output into `(major, minor)`.
///
/// Requires a line starting with `tmux ` (ignoring noisy shell rc output before or after it) and
/// takes the first `X.Y` pair on the last such line: `tmux 3.6` -> `(3, 6)`, `tmux 3.3a` ->
/// `(3, 3)`, `tmux next-3.7` -> `(3, 7)`, `tmux openbsd-7.4` -> `(7, 4)`. Unrecognizable output
/// (such as `tmux master`, non-tmux banners, or empty output) returns `None`.
pub fn parse_tmux_version(output: &str) -> Option<(u32, u32)> {
    let rest = output
        .lines()
        .map(str::trim)
        .filter_map(|line| line.strip_prefix("tmux "))
        .next_back()?;
    let bytes = rest.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i].is_ascii_digit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_digit() {
                i += 1;
            }
            if i < bytes.len()
                && bytes[i] == b'.'
                && bytes.get(i + 1).is_some_and(u8::is_ascii_digit)
            {
                let major: u32 = rest[start..i].parse().ok()?;
                let mut j = i + 1;
                while j < bytes.len() && bytes[j].is_ascii_digit() {
                    j += 1;
                }
                let minor: u32 = rest[i + 1..j].parse().ok()?;
                return Some((major, minor));
            }
        } else {
            i += 1;
        }
    }
    None
}

/// Returns whether `version` meets [`MIN_TMUX_VERSION`].
pub fn version_supported(version: (u32, u32)) -> bool {
    version >= MIN_TMUX_VERSION
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn native_errors_keep_their_classification_and_causal_chain() {
        use crate::client::CoreError;
        use crate::ops::ListSessionsError;
        use std::error::Error;
        use std::io;

        fn nested_io(error: &dyn Error) -> io::ErrorKind {
            error
                .source()
                .unwrap()
                .source()
                .unwrap()
                .downcast_ref::<io::Error>()
                .unwrap()
                .kind()
        }

        let core = CoreError::Transport(TransportError::Backend(Box::new(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "backend",
        ))));
        assert_eq!(nested_io(&core), io::ErrorKind::PermissionDenied);
        assert_eq!(core.retry_class(), RetryClass::Transient);

        let listing = ListSessionsError::Transport(TransportError::Io(io::Error::new(
            io::ErrorKind::TimedOut,
            "transport",
        )));
        assert_eq!(nested_io(&listing), io::ErrorKind::TimedOut);
        assert_eq!(listing.retry_class(), RetryClass::Transient);

        let lost = CoreError::TransportLost(Some(io::Error::from(io::ErrorKind::BrokenPipe)));
        assert!(lost.source().unwrap().is::<io::Error>());
        assert_eq!(lost.retry_class(), RetryClass::Transient);

        let remote = ListSessionsError::Remote {
            failure: RemoteFailure::NoServer,
            exit_code: Some(1),
            stderr: b"no server running".to_vec(),
        };
        assert!(remote.source().is_none());
        assert_eq!(remote.retry_class(), RetryClass::NeedsUser);
        let malformed = ListSessionsError::Malformed { line: vec![255] };
        assert_eq!(malformed.retry_class(), RetryClass::Transient);
        assert!(malformed.source().is_none());
    }

    #[test]
    fn diagnostics_keep_operation_context_without_a_cause_for_plain_refusals() {
        use crate::client::CoreError;
        use crate::ops::ListSessionsError;
        use std::error::Error;

        let remote = CoreError::Remote {
            failure: RemoteFailure::Other,
            exit_code: Some(3),
            stderr: b"remote detail\n".to_vec(),
        };
        let listing = ListSessionsError::Remote {
            failure: RemoteFailure::Other,
            exit_code: Some(5),
            stderr: b"listing detail\n".to_vec(),
        };
        for (diagnostic, exit, stderr) in [
            (remote.to_string(), "Some(3)", "remote detail"),
            (listing.to_string(), "Some(5)", "listing detail"),
        ] {
            assert!(diagnostic.contains(exit), "{diagnostic}");
            assert!(diagnostic.ends_with(stderr), "{diagnostic}");
        }
        for (failure, class, diagnostic) in [
            (
                CoreError::from(ControlFailure::WindowGone),
                RetryClass::NeedsUser,
                "window unavailable",
            ),
            (
                CoreError::from(ControlFailure::PaneGone),
                RetryClass::NeedsUser,
                "pane unavailable",
            ),
            (
                CoreError::from(ControlFailure::SessionGone),
                RetryClass::NeedsUser,
                "target generation",
            ),
            (
                CoreError::from(ControlFailure::InvalidArgument(InvalidArgument::Grid)),
                RetryClass::Fatal,
                "Grid",
            ),
            (
                CoreError::from(ControlFailure::MissingInputModes),
                RetryClass::Transient,
                "MissingInputModes",
            ),
            (
                CoreError::from(ControlFailure::Rejected(Rejection::LayoutChanged)),
                RetryClass::Fatal,
                "LayoutChanged",
            ),
            (
                CoreError::Busy(BusyReason::Sizing),
                RetryClass::Fatal,
                "Sizing",
            ),
            (
                CoreError::TransportLost(None),
                RetryClass::Transient,
                "control stream lost",
            ),
        ] {
            assert_eq!(failure.retry_class(), class);
            assert!(failure.source().is_none());
            assert!(failure.to_string().contains(diagnostic), "{failure}");
        }
        let lost = CoreError::TransportLost(Some(std::io::Error::other("read interrupted")));
        assert!(lost.to_string().contains("read interrupted"));
    }

    fn c(exit: i32, stderr: &str) -> RemoteFailure {
        classify_failure(Some(exit), stderr.as_bytes())
    }

    #[test]
    fn ssh_unreachable_shapes() {
        for msg in [
            "ssh: connect to host pi port 22: Connection timed out\r\n",
            "ssh: connect to host pi port 22: No route to host",
            "ssh: Could not resolve hostname nope.invalid: Name or service not known",
            "ssh: connect to host pi port 22: Connection refused",
            "ssh: connect to host pi port 22: Network is unreachable",
            "Connection closed by 100.1.2.3 port 22",
            "Connection reset by 100.1.2.3 port 22",
        ] {
            assert_eq!(c(255, msg), RemoteFailure::Unreachable, "{msg:?}");
        }
    }

    #[test]
    fn ssh_auth_shapes() {
        for msg in [
            "tim@pi: Permission denied (publickey,password).",
            "Host key verification failed.",
            "Received disconnect from 100.1.2.3: Too many authentication failures",
        ] {
            assert_eq!(c(255, msg), RemoteFailure::AuthFailed, "{msg:?}");
        }
    }

    #[test]
    fn check_mode_reauth_extracts_url() {
        let msg = "# Tailscale SSH requires an additional check.\n\
                   # To authenticate, visit: https://login.tailscale.com/a/abc123def\n";
        assert_eq!(
            c(255, msg),
            RemoteFailure::CheckReauth {
                url: "https://login.tailscale.com/a/abc123def".to_string()
            }
        );
        // A URL without the reauth shape is NOT a reauth.
        assert_eq!(
            c(255, "banner: see https://example.com\nConnection refused"),
            RemoteFailure::Unreachable
        );
    }

    #[test]
    fn ssh_exit_wins_over_tmux_looking_text() {
        // Exit 255 is ssh's; even if a banner mentions tmux errors.
        assert_eq!(
            c(255, "motd: no server running here!\nConnection timed out"),
            RemoteFailure::Unreachable
        );
        assert_eq!(c(255, "no server running on /tmp/x"), RemoteFailure::Other);
    }

    #[test]
    fn tmux_missing_is_127_not_1() {
        assert_eq!(
            c(127, "bash: line 1: tmux: command not found"),
            RemoteFailure::TmuxMissing
        );
        assert_eq!(c(127, "sh: tmux: not found"), RemoteFailure::TmuxMissing);
        // Through the remote PATH-fallback wrapper (`exec tmux` in dash, bash, busybox).
        for wording in [
            "tmux: 1: exec: tmux: not found",
            "tmux: line 1: exec: tmux: not found",
            "tmux: exec: line 0: tmux: not found",
        ] {
            assert_eq!(c(127, wording), RemoteFailure::TmuxMissing, "{wording}");
        }
        // Exit 1 with the same text is tmux's problem, not the shell's.
        assert_eq!(c(1, "tmux: command not found"), RemoteFailure::Other);
    }

    #[test]
    fn both_dead_server_shapes() {
        assert_eq!(
            c(1, "no server running on /tmp/tmux-1000/default"),
            RemoteFailure::NoServer
        );
        assert_eq!(
            c(
                1,
                "error connecting to /tmp/tmux-1000/sock (No such file or directory)"
            ),
            RemoteFailure::NoServer
        );
    }

    #[test]
    fn session_not_found_with_and_without_name() {
        assert_eq!(
            c(1, "can't find session: nope"),
            RemoteFailure::SessionNotFound {
                name: Some("nope".to_string())
            }
        );
        assert_eq!(
            c(1, "can't find session"),
            RemoteFailure::SessionNotFound { name: None }
        );
    }

    #[test]
    fn junk_is_other() {
        assert_eq!(c(1, ""), RemoteFailure::Other);
        assert_eq!(
            c(2, "usage: tmux kill-session [-aC] [-t target-session]"),
            RemoteFailure::Other
        );
        assert_eq!(
            classify_failure(None, b"killed by signal"),
            RemoteFailure::Other
        );
        // Non-UTF-8 stderr must not panic.
        assert_eq!(
            classify_failure(Some(1), &[0xff, 0xfe, b'x']),
            RemoteFailure::Other
        );
    }

    #[test]
    fn version_parse_table_and_floor() {
        assert_eq!(parse_tmux_version("tmux 3.2\n"), Some((3, 2)));
        assert_eq!(parse_tmux_version("tmux 3.2a"), Some((3, 2)));
        assert_eq!(parse_tmux_version("tmux 3.6\n"), Some((3, 6)));
        assert_eq!(parse_tmux_version("tmux 3.3a"), Some((3, 3)));
        assert_eq!(parse_tmux_version("tmux 3.10"), Some((3, 10)));
        assert_eq!(parse_tmux_version("tmux 3.1c\n"), Some((3, 1)));
        assert_eq!(parse_tmux_version("tmux next-3.7"), Some((3, 7)));
        assert_eq!(parse_tmux_version("tmux 1.8"), Some((1, 8)));
        assert_eq!(parse_tmux_version("tmux openbsd-7.4"), Some((7, 4)));
        assert_eq!(
            parse_tmux_version("Welcome to Ubuntu 24.04\ntmux 3.1c\nbye 9.9\n"),
            Some((3, 1)),
            "noisy shell rc lines around tmux -V must not shadow tmux's own version"
        );
        assert_eq!(
            parse_tmux_version("Welcome to Ubuntu 24.04\n"),
            None,
            "non-tmux output must never pass as a tmux version"
        );
        assert_eq!(
            parse_tmux_version("Welcome to Ubuntu 24.04\ntmux master\n"),
            None
        );
        assert_eq!(parse_tmux_version("tmux master"), None);
        assert_eq!(parse_tmux_version(""), None);
        assert_eq!(parse_tmux_version("tmux 3"), None);
        assert_eq!(parse_tmux_version("tmux 3."), None);
        assert_eq!(parse_tmux_version("tmux .2"), None);
        assert_eq!(parse_tmux_version("tmux 99999999999999999999.0"), None);
        assert_eq!(
            parse_tmux_version(&String::from_utf8_lossy(b"\xff\xfetmux 3.2a\n")),
            None
        );
        assert_eq!(
            parse_tmux_version(&String::from_utf8_lossy(b"\xff\xfe\ntmux 3.2a\n")),
            Some((3, 2))
        );

        assert!(version_supported((3, 2)));
        assert!(version_supported((3, 6)));
        assert!(version_supported((3, 10)));
        assert!(version_supported((10, 0)));
        assert!(!version_supported((3, 1)));
        assert!(!version_supported((1, 8)));
        assert!(!version_supported((2, 9)));
        assert_eq!(
            remote_retry(&RemoteFailure::TmuxTooOld {
                found: Some("3.1".into()),
            }),
            RetryClass::NeedsUser
        );
    }
}
