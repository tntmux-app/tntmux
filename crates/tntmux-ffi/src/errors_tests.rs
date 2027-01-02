use tntmux_core::client::CoreError;
use tntmux_core::failure::{
    BusyReason as CoreBusyReason, Deadline, InvalidArgument, Rejection, RemoteFailure,
};
use tntmux_core::hostkey::FirstContact as CoreFirstContact;
use tntmux_core::transport::{CredentialError, TransportError};

use crate::errors::map_error;
use crate::{
    BusyReason, InvalidArgumentReason, RejectionReason, RetryClass, TimeoutOperation, TntmuxError,
};

fn test_transport(error: TransportError) -> TntmuxError {
    map_error(CoreError::Transport(error))
}

#[test]
fn a_missing_tmux_is_its_own_error_not_a_malformed_reply() {
    let remote = |code, stderr: &str| {
        map_error(CoreError::Remote {
            failure: tntmux_core::failure::classify_failure(Some(code), stderr.as_bytes()),
            exit_code: Some(code),
            stderr: stderr.as_bytes().to_vec(),
        })
    };
    assert!(matches!(
        remote(127, "zsh:1: command not found: tmux"),
        TntmuxError::TmuxMissing {
            retry: RetryClass::NeedsUser
        }
    ));
    assert!(matches!(
        remote(1, "unexpected"),
        TntmuxError::Protocol {
            retry: RetryClass::Transient
        }
    ));
}

#[test]
fn a_check_mode_reauth_is_its_own_error_with_its_link() {
    // An unconfirmed Tailscale SSH sign-in, which the russh banner or
    // OpenSSH's stderr reports, is not a failed authentication, so Retry gets
    // a new link.
    let url = "https://login.tailscale.com/a/abc";
    assert!(matches!(
        test_transport(TransportError::CheckReauth { url: url.into() }),
        TntmuxError::CheckReauth { url: got, retry: RetryClass::NeedsUser } if got == url
    ));
    let stderr =
        format!("# Tailscale SSH requires an additional check.\n# To authenticate, visit: {url}\n");
    assert!(matches!(
        map_error(CoreError::Remote {
            failure: tntmux_core::failure::classify_failure(Some(255), stderr.as_bytes()),
            exit_code: Some(255),
            stderr: stderr.into_bytes(),
        }),
        TntmuxError::CheckReauth { url: got, retry: RetryClass::NeedsUser } if got == url
    ));
    // Other authentication failures stay Auth.
    assert!(matches!(
        test_transport(TransportError::NoUser),
        TntmuxError::Auth { .. }
    ));
}

#[test]
fn remote_failures_map_to_their_typed_errors() {
    let remote = |failure| {
        map_error(CoreError::Remote {
            failure,
            exit_code: None,
            stderr: b" ssh: denied \n".to_vec(),
        })
    };
    assert!(matches!(
        remote(RemoteFailure::AuthFailed),
        TntmuxError::Auth {
            retry: RetryClass::NeedsUser
        }
    ));
    assert!(matches!(
        remote(RemoteFailure::Unreachable),
        TntmuxError::Connect {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        remote(RemoteFailure::SessionNotFound { name: Some("work".into()) }),
        TntmuxError::SessionNotFound { name: Some(name), retry: RetryClass::NeedsUser } if name == "work"
    ));
    assert!(matches!(
        remote(RemoteFailure::SessionNotFound { name: None }),
        TntmuxError::SessionNotFound {
            name: None,
            retry: RetryClass::NeedsUser
        }
    ));
    assert!(matches!(
        remote(RemoteFailure::NoServer),
        TntmuxError::SessionNotFound {
            name: None,
            retry: RetryClass::NeedsUser
        }
    ));
    assert!(matches!(
        remote(RemoteFailure::TmuxTooOld {
            found: Some("3.1".into()),
        }),
        TntmuxError::TmuxTooOld {
            found: Some(found),
            retry: RetryClass::NeedsUser
        } if found == "3.1"
    ));
    assert!(matches!(
        remote(RemoteFailure::TmuxTooOld { found: None }),
        TntmuxError::TmuxTooOld {
            found: None,
            retry: RetryClass::NeedsUser
        }
    ));
}

#[test]
fn closed_error_remains_closed_enum() {
    assert!(matches!(
        map_error(CoreError::Closed),
        TntmuxError::Closed { .. }
    ));
}

#[test]
fn transport_and_attach_failures_keep_the_connection_recovery_policy() {
    assert!(matches!(
        map_error(CoreError::Timeout(Deadline::Attach)),
        TntmuxError::Timeout {
            reason: TimeoutOperation::AttachDeadline,
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        map_error(CoreError::TransportLost(None)),
        TntmuxError::RetryableTransport {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        test_transport(TransportError::ConnectionDead),
        TntmuxError::RetryableTransport { .. }
    ));
    assert!(matches!(
        map_error(CoreError::TargetChanged),
        TntmuxError::TargetChanged { .. }
    ));
    assert!(matches!(
        map_error(CoreError::Protocol(
            tntmux_core::failure::ProtocolFailure::MissingSessionIdentity
        )),
        TntmuxError::Protocol {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        test_transport(TransportError::Io(std::io::Error::other("local machinery"))),
        TntmuxError::Internal {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        test_transport(TransportError::Backend(Box::new(std::io::Error::other(
            "backend"
        )))),
        TntmuxError::Internal {
            retry: RetryClass::Transient
        }
    ));
    assert!(matches!(
        test_transport(TransportError::AuthFailed {
            methods_tried: vec![],
            banner: None
        }),
        TntmuxError::Auth { .. }
    ));
}

#[test]
fn native_request_failures_preserve_the_reason_and_recovery_class() {
    for (reason, expected) in [
        (CoreBusyReason::Sizing, BusyReason::SizingPending),
        (CoreBusyReason::Geometry, BusyReason::GeometryPending),
        (CoreBusyReason::Lifecycle, BusyReason::LifecyclePending),
    ] {
        assert!(matches!(
            map_error(CoreError::Busy(reason)),
            TntmuxError::Busy { reason, retry: RetryClass::Fatal } if reason == expected
        ));
    }
    for (operation, expected) in [
        (Deadline::Attach, TimeoutOperation::AttachDeadline),
        (Deadline::Register, TimeoutOperation::RegisterDeadline),
        (Deadline::Request, TimeoutOperation::RequestDeadline),
        (
            Deadline::ReleaseSizing,
            TimeoutOperation::ReleaseSizingDeadline,
        ),
        (Deadline::Lifecycle, TimeoutOperation::LifecycleDeadline),
    ] {
        assert!(matches!(
            map_error(CoreError::Timeout(operation)),
            TntmuxError::Timeout { reason, retry: RetryClass::Transient } if reason == expected
        ));
    }
    for (argument, expected) in [
        (InvalidArgument::Grid, InvalidArgumentReason::InvalidGrid),
        (InvalidArgument::Name, InvalidArgumentReason::InvalidName),
        (
            InvalidArgument::PaneSelection,
            InvalidArgumentReason::InvalidPaneSelection,
        ),
        (
            InvalidArgument::DividerDisplacement,
            InvalidArgumentReason::InvalidDisplacement,
        ),
    ] {
        assert!(matches!(
            map_error(CoreError::InvalidArgument(argument)),
            TntmuxError::InvalidArgument { reason, retry: RetryClass::Fatal } if reason == expected
        ));
    }
    for (rejection, expected) in [
        (Rejection::LayoutChanged, RejectionReason::LayoutChanged),
        (
            Rejection::LayoutUnavailable,
            RejectionReason::LayoutUnavailable,
        ),
        (Rejection::UnzoomRequired, RejectionReason::UnzoomRequired),
        (Rejection::DividerGone, RejectionReason::DividerGone),
        (
            Rejection::DividerNotResizable,
            RejectionReason::DividerNotResizable,
        ),
        (Rejection::DividerAtLimit, RejectionReason::DividerAtLimit),
        (
            Rejection::ScrollbarsEnabled,
            RejectionReason::ScrollbarsEnabled,
        ),
        (Rejection::NotWindowOwner, RejectionReason::NotWindowOwner),
        (Rejection::GridNotApplied, RejectionReason::GridNotApplied),
        (
            Rejection::OutputSelectionChanged,
            RejectionReason::OutputSelectionChanged,
        ),
        (
            Rejection::Command(b"raw command error".to_vec()),
            RejectionReason::CommandRejected,
        ),
        (
            Rejection::Visibility(b"raw visibility error".to_vec()),
            RejectionReason::VisibilityRejected,
        ),
        (
            Rejection::ReplacementWindowNotRemoved,
            RejectionReason::ReplacementWindowNotRemoved,
        ),
    ] {
        let expected_retry = if expected == RejectionReason::VisibilityRejected {
            RetryClass::Transient
        } else {
            RetryClass::Fatal
        };
        assert!(matches!(
            map_error(CoreError::Rejected(rejection)),
            TntmuxError::Rejected { reason, retry, .. } if reason == expected && retry == expected_retry
        ));
    }
    assert!(matches!(
        map_error(CoreError::WindowGone),
        TntmuxError::WindowGone {
            retry: RetryClass::NeedsUser
        }
    ));
    assert!(matches!(
        map_error(CoreError::PaneGone),
        TntmuxError::PaneGone {
            retry: RetryClass::NeedsUser
        }
    ));
}

#[test]
fn tmux_command_rejections_retain_bounded_control_reply_detail() {
    for (bytes, expected) in [
        (
            b" no space for new pane\n".as_slice(),
            Some("no space for new pane".to_owned()),
        ),
        (b" \n", None),
        (&[b'x'; 2048], Some("x".repeat(1024))),
    ] {
        assert!(matches!(
            map_error(CoreError::Rejected(Rejection::Command(bytes.to_vec()))),
            TntmuxError::Rejected {
                reason: RejectionReason::CommandRejected,
                retry: RetryClass::Fatal,
                detail,
            } if detail == expected
        ));
    }
}

#[test]
fn host_key_transport_errors_remain_structured() {
    let contact = CoreFirstContact {
        host: "example".into(),
        port: 2222,
        algorithm: "ssh-ed25519".into(),
        fingerprint_sha256: "SHA256:shown".into(),
        public_key_openssh: "ssh-ed25519 AAAA".into(),
        known_other_algorithms: vec!["ssh-rsa".into()],
    };
    match test_transport(TransportError::HostKeyUnknown {
        first_contact: Box::new(contact),
    }) {
        TntmuxError::HostKeyUnknown { contact, .. } => {
            assert_eq!(contact.host, "example");
            assert_eq!(contact.port, 2222);
            assert_eq!(contact.known_other_algorithms, ["ssh-rsa"]);
        }
        other => panic!("unknown key was collapsed: {other:?}"),
    }
    assert!(matches!(
        test_transport(TransportError::HostKeyMismatch {
            host: "example".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            expected: vec!["SHA256:old".into()],
            got: "SHA256:new".into(),
            source: tntmux_core::hostkey::TrustSource::KnownHosts,
        }),
        TntmuxError::HostKeyMismatch { port: 22, .. }
    ));
    assert!(matches!(
        test_transport(TransportError::HostKeyRevoked {
            host: "example".into(),
            port: 22,
            algorithm: "ssh-ed25519".into(),
            fingerprint: "SHA256:revoked".into(),
            source: tntmux_core::hostkey::TrustSource::KnownHosts,
        }),
        TntmuxError::HostKeyRevoked { .. }
    ));
    assert!(matches!(
        test_transport(TransportError::HostKeySource(
            tntmux_core::hostkey::HostKeyError::Source("unreadable".into())
        )),
        TntmuxError::HostKeySource { .. }
    ));
}

#[test]
fn an_unreadable_password_maps_to_a_typed_credential_error() {
    for (error, lost) in [
        (CredentialError::Lost, true),
        (CredentialError::Busy, false),
    ] {
        let mapped = test_transport(TransportError::CredentialUnavailable {
            method: tntmux_core::transport::AuthMethod::Password,
            error,
        });
        match mapped {
            TntmuxError::CredentialUnavailable { lost: got, retry } => {
                assert_eq!(got, lost);
                assert_eq!(
                    retry,
                    if lost {
                        RetryClass::NeedsUser
                    } else {
                        RetryClass::Transient
                    }
                );
            }
            other => panic!("expected CredentialUnavailable, got {other:?}"),
        }
    }
}
