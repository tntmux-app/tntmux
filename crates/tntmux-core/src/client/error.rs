//! Errors and retry classes for client operations.

use crate::failure::{
    BusyReason, ControlFailure, Deadline, InvalidArgument, ProtocolFailure, Rejection,
    RemoteFailure, RetryClass, remote_retry, transport_retry,
};
use crate::transport::TransportError;

#[derive(Debug)]
pub enum CoreError {
    Transport(TransportError),
    Remote {
        failure: RemoteFailure,
        exit_code: Option<i32>,
        stderr: Vec<u8>,
    },
    SessionNotFound(String),
    TargetChanged,
    WindowGone,
    PaneGone,
    TransportLost(Option<std::io::Error>),
    Busy(BusyReason),
    Timeout(Deadline),
    InvalidArgument(InvalidArgument),
    Rejected(Rejection),
    Protocol(ProtocolFailure),
    Closed,
}

impl std::fmt::Display for CoreError {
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
            Self::SessionNotFound(name) => write!(f, "session not found: {name}"),
            Self::TargetChanged => write!(f, "tmux target generation changed or is unavailable"),
            Self::WindowGone => write!(f, "tmux window unavailable"),
            Self::PaneGone => write!(f, "tmux pane unavailable"),
            Self::TransportLost(Some(source)) => write!(f, "control stream I/O: {source}"),
            Self::TransportLost(None) => write!(f, "control stream lost"),
            Self::Busy(reason) => write!(f, "busy: {reason:?}"),
            Self::Timeout(operation) => write!(f, "deadline expired: {operation:?}"),
            Self::InvalidArgument(argument) => write!(f, "invalid argument: {argument:?}"),
            Self::Rejected(reason) => write!(f, "rejected: {reason:?}"),
            Self::Protocol(reason) => write!(f, "protocol: {reason:?}"),
            Self::Closed => write!(f, "core or session is closed"),
        }
    }
}

impl std::error::Error for CoreError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Self::Transport(source) => Some(source),
            Self::TransportLost(Some(source)) => Some(source),
            _ => None,
        }
    }
}

impl CoreError {
    pub fn retry_class(&self) -> RetryClass {
        match self {
            Self::Transport(error) => transport_retry(error),
            Self::Remote { failure, .. } => remote_retry(failure),
            Self::TransportLost(_)
            | Self::Timeout(_)
            | Self::Protocol(_)
            | Self::Rejected(Rejection::Visibility(_)) => RetryClass::Transient,
            Self::SessionNotFound(_) | Self::TargetChanged | Self::WindowGone | Self::PaneGone => {
                RetryClass::NeedsUser
            }
            Self::Busy(_) | Self::Rejected(_) | Self::InvalidArgument(_) | Self::Closed => {
                RetryClass::Fatal
            }
        }
    }
}

impl From<ControlFailure> for CoreError {
    fn from(error: ControlFailure) -> Self {
        match error {
            ControlFailure::WindowGone => Self::WindowGone,
            ControlFailure::PaneGone => Self::PaneGone,
            ControlFailure::SessionGone => Self::TargetChanged,
            ControlFailure::InvalidArgument(argument) => Self::InvalidArgument(argument),
            ControlFailure::Rejected(reason) => Self::Rejected(reason),
            ControlFailure::MissingInputModes => Self::Protocol(ProtocolFailure::MissingInputModes),
        }
    }
}

impl From<TransportError> for CoreError {
    fn from(value: TransportError) -> Self {
        Self::Transport(value)
    }
}
