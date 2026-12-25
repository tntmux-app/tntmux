//! Safe operational warnings for a client-supplied `log` sink.

use crate::control::model::Issue;
#[cfg(feature = "transport-russh")]
use crate::energy::ProbeKind;
use crate::failure::{RemoteFailure, classify_failure};
use crate::transport::ExecOutput;

/// Records on this target are safe to export. Use fixed labels and typed
/// values only. Protocol strings, stderr, user identifiers, and error displays
/// can contain secrets and must never be sent to this target.
pub const TARGET: &str = "tntmux::diagnostics";

pub(crate) fn protocol_issue(issue: &Issue) {
    let kind = match issue {
        Issue::OrphanReply => "orphan_reply",
        Issue::CommandFailed { command } => {
            log::warn!(target: TARGET, "tmux.protocol_issue kind=command_failed command={command}");
            return;
        }
        Issue::CommandRejected => "command_rejected",
        Issue::BadFormatLine { .. } => "bad_format_line",
        Issue::BadLayout { .. } => "bad_layout",
    };
    log::warn!(target: TARGET, "tmux.protocol_issue kind={kind}");
}

/// The untyped exec export has no fixed operation narrower than exec.
pub fn report_exec_failure(output: &ExecOutput) {
    if !output.success() && log::log_enabled!(target: TARGET, log::Level::Warn) {
        let failure = classify_failure(output.exit_code, &output.stderr);
        remote_exit(
            "exec",
            Some(&failure),
            output.exit_code,
            !output.stderr.is_empty(),
        );
    }
}

pub(crate) fn remote_exit(
    operation: &'static str,
    failure: Option<&RemoteFailure>,
    status: Option<i32>,
    stderr_seen: bool,
) {
    let kind = match failure {
        Some(RemoteFailure::Unreachable) => "unreachable",
        Some(RemoteFailure::AuthFailed) => "auth_failed",
        Some(RemoteFailure::CheckReauth { .. }) => "check_reauth",
        Some(RemoteFailure::NoServer) => "no_server",
        Some(RemoteFailure::SessionNotFound { .. }) => "session_not_found",
        Some(RemoteFailure::TmuxMissing) => "tmux_missing",
        Some(RemoteFailure::TmuxTooOld { .. }) => "tmux_too_old",
        Some(RemoteFailure::Other) | None => "unclassified",
    };
    log::warn!(
        target: TARGET,
        "tmux.remote_exit operation={operation} kind={kind} status={status:?} stderr_seen={stderr_seen}",
    );
}

pub(crate) fn reply_watchdog_overdue(overdue_ms: u64) {
    log::warn!(
        target: TARGET,
        "tmux.reply_watchdog_overdue overdue_ms={overdue_ms}",
    );
}

#[cfg(feature = "transport-russh")]
pub(crate) fn stream_stalled(stream: &'static str) {
    log::warn!(target: TARGET, "ssh.stream_stalled stream={stream}");
}

#[cfg(feature = "transport-russh")]
pub(crate) fn keepalive_failed(kind: ProbeKind, timed_out: bool) {
    let kind = match kind {
        ProbeKind::Quiet => "quiet",
        ProbeKind::Resume => "resume",
    };
    log::warn!(
        target: TARGET,
        "ssh.keepalive_failed kind={kind} timed_out={timed_out}",
    );
}

pub(crate) fn control_register_timeout() {
    log::warn!(target: TARGET, "tmux.control_register_timeout");
}

pub(crate) fn control_request_timeout() {
    log::warn!(target: TARGET, "tmux.control_request_timeout");
}

pub(crate) fn sizing_release_timeout() {
    log::warn!(target: TARGET, "tmux.sizing_release_timeout");
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::control::frame::WindowId;
    use std::sync::Mutex;

    struct Capture(Mutex<Vec<String>>);

    impl log::Log for Capture {
        fn enabled(&self, metadata: &log::Metadata<'_>) -> bool {
            metadata.target() == TARGET
        }

        fn log(&self, record: &log::Record<'_>) {
            if self.enabled(record.metadata()) {
                self.0.lock().unwrap().push(record.args().to_string());
            }
        }

        fn flush(&self) {}
    }

    #[tokio::test]
    async fn diagnostics_use_fixed_labels_and_drop_protocol_and_stderr_values() {
        static CAPTURE: Capture = Capture(Mutex::new(Vec::new()));
        log::set_logger(&CAPTURE).unwrap();
        log::set_max_level(log::LevelFilter::Warn);

        protocol_issue(&Issue::OrphanReply);
        protocol_issue(&Issue::CommandFailed {
            command: "refresh-client -B",
        });
        protocol_issue(&Issue::CommandRejected);
        protocol_issue(&Issue::BadFormatLine {
            line: b"secret-screen".to_vec(),
        });
        protocol_issue(&Issue::BadLayout {
            window: WindowId(42424242),
        });
        let stderr = b"can't find session: secret-session";
        let failure = crate::failure::classify_failure(Some(1), stderr);
        remote_exit("test-command", Some(&failure), Some(1), true);
        for failure in [
            RemoteFailure::Unreachable,
            RemoteFailure::AuthFailed,
            RemoteFailure::CheckReauth {
                url: "secret-url".into(),
            },
            RemoteFailure::NoServer,
            RemoteFailure::TmuxMissing,
            RemoteFailure::TmuxTooOld {
                found: Some("3.1".into()),
            },
            RemoteFailure::Other,
        ] {
            remote_exit("test-command", Some(&failure), Some(255), false);
        }
        remote_exit("test-command", None, None, false);

        let no_server = async |_: Vec<String>| {
            Ok(ExecOutput {
                exit_code: Some(1),
                stdout: Vec::new(),
                stderr: b"no server running on secret-socket".to_vec(),
            })
        };
        assert!(
            crate::ops::list_session_windows(no_server, None)
                .await
                .unwrap()
                .is_empty()
        );
        let output = || ExecOutput {
            exit_code: Some(73),
            stdout: b"secret-output".to_vec(),
            stderr: b"secret-session: duplicate".to_vec(),
        };
        assert!(
            crate::ops::new_session(async |_| Ok(output()), None, "test")
                .await
                .is_err()
        );
        report_exec_failure(&output());
        reply_watchdog_overdue(20_500);
        #[cfg(feature = "transport-russh")]
        {
            stream_stalled("stdout");
            stream_stalled("stderr");
            keepalive_failed(ProbeKind::Quiet, true);
            keepalive_failed(ProbeKind::Resume, false);
        }
        control_register_timeout();
        control_request_timeout();
        sizing_release_timeout();

        let messages = CAPTURE.0.lock().unwrap();
        for kind in [
            "orphan_reply",
            "command_failed command=refresh-client -B",
            "command_rejected",
            "bad_format_line",
            "bad_layout",
        ] {
            assert!(messages.contains(&format!("tmux.protocol_issue kind={kind}")));
        }
        for operation in ["new-session", "exec"] {
            assert!(messages.contains(&format!(
                "tmux.remote_exit operation={operation} kind=unclassified status=Some(73) stderr_seen=true"
            )));
        }
        assert!(
            !messages
                .iter()
                .any(|entry| entry.contains("operation=list-session-windows kind=no_server"))
        );
        assert!(messages.contains(&"tmux.remote_exit operation=test-command kind=tmux_too_old status=Some(255) stderr_seen=false".into()));
        assert!(messages.contains(&"tmux.remote_exit operation=test-command kind=session_not_found status=Some(1) stderr_seen=true".into()));
        for expected in [
            "tmux.reply_watchdog_overdue overdue_ms=20500",
            #[cfg(feature = "transport-russh")]
            "ssh.stream_stalled stream=stdout",
            #[cfg(feature = "transport-russh")]
            "ssh.stream_stalled stream=stderr",
            #[cfg(feature = "transport-russh")]
            "ssh.keepalive_failed kind=quiet timed_out=true",
            #[cfg(feature = "transport-russh")]
            "ssh.keepalive_failed kind=resume timed_out=false",
            "tmux.control_register_timeout",
            "tmux.control_request_timeout",
            "tmux.sizing_release_timeout",
        ] {
            assert!(
                messages.contains(&expected.to_string()),
                "missing diagnostic message: {expected}"
            );
        }
        assert!(
            !messages
                .iter()
                .any(|s| s.contains("secret") || s.contains("42424242"))
        );
    }
}
