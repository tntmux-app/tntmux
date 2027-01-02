//! Maps core failures to the errors and retry classes exposed to callers.

use tntmux_core::client::CoreError;
use tntmux_core::failure::{
    BusyReason as CoreBusyReason, Deadline, InvalidArgument, Rejection, RemoteFailure,
    RetryClass as CoreRetryClass,
};
use tntmux_core::hostkey::PinStoreError;
#[cfg(feature = "desktop")]
use tntmux_core::hostkey::TrustSource;
use tntmux_core::transport::{CredentialError, TransportError};

use crate::HostKeyFirstContact;
#[cfg(doc)]
use crate::{CredentialFailure, CredentialSource, SessionHandle, TntmuxCore};

/// Which trust source produced a terminal [`TntmuxError::HostKeyMismatch`] or
/// [`TntmuxError::HostKeyRevoked`] verdict on desktop.
#[cfg(feature = "desktop")]
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum HostKeyTrustSource {
    /// Tailscale control-plane distributed `sshHostKeys`.
    Tailnet,
    /// User-managed OpenSSH `known_hosts` file (read-only to TNTmux).
    KnownHosts,
    /// TNTmux's writable TOFU pin store (`host_pins`).
    AppPinStore,
}

#[cfg(feature = "desktop")]
impl From<TrustSource> for HostKeyTrustSource {
    fn from(value: TrustSource) -> Self {
        match value {
            TrustSource::Tailnet => Self::Tailnet,
            TrustSource::KnownHosts => Self::KnownHosts,
            TrustSource::AppPinStore => Self::AppPinStore,
        }
    }
}

/// Whether a failed request is worth retrying, as the core classifies the failure.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum RetryClass {
    /// A retry without the user's action can succeed.
    Transient,
    /// A retry needs the user to act first, such as by accepting a host key or signing in.
    NeedsUser,
    /// An automatic retry doesn't help.
    Fatal,
}

impl From<CoreRetryClass> for RetryClass {
    fn from(value: CoreRetryClass) -> Self {
        match value {
            CoreRetryClass::Transient => Self::Transient,
            CoreRetryClass::NeedsUser => Self::NeedsUser,
            CoreRetryClass::Fatal => Self::Fatal,
        }
    }
}

/// Why a request found its target busy.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum BusyReason {
    /// [`SessionHandle::size_window`] found another request on the window unconfirmed.
    SizingPending,
    /// A pane edit or divider move found another request on the window unconfirmed.
    GeometryPending,
    /// A suspension is still in progress.
    LifecyclePending,
}

/// Which deadline expired.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum TimeoutOperation {
    /// Attaching to a session and seeding it took more than 30 seconds.
    AttachDeadline,
    /// The session actor didn't register a new lease within 30 seconds.
    RegisterDeadline,
    /// The session actor didn't answer a lease's request within 30 seconds.
    RequestDeadline,
    /// Releasing a window's size took more than 2 seconds.
    ReleaseSizingDeadline,
    /// A suspension didn't confirm its cleanup within 5 seconds.
    LifecycleDeadline,
}

/// Which argument was invalid.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum InvalidArgumentReason {
    /// A window size of fewer than 2 columns or rows, or an acquire without a size.
    InvalidGrid,
    /// A name that tmux can't take literally: one with leading or trailing whitespace, a control
    /// character, more than 160 characters, or a trailing `;`. A session name also can't be
    /// empty or contain `:` or `.`.
    InvalidName,
    /// A pane that isn't in the window, or a swap of a pane with itself.
    InvalidPaneSelection,
    /// A divider move of 0 cells, or of more than 65,535.
    InvalidDisplacement,
    /// Input of more than 1 MiB.
    InputTooLarge,
    /// Key material that the key helpers can't read, make, or encode.
    InvalidPublicKey,
}

/// Why the core or tmux refused a request.
#[derive(uniffi::Enum, Debug, Clone, Copy, PartialEq, Eq)]
pub enum RejectionReason {
    /// The window's layout differs from the request's layout token.
    LayoutChanged,
    /// The window's layout isn't known.
    LayoutUnavailable,
    /// The edit needs the window unzoomed.
    UnzoomRequired,
    /// The divider doesn't exist.
    DividerGone,
    /// No pane can be resized to move the divider.
    DividerNotResizable,
    /// The divider can't move further that way.
    DividerAtLimit,
    /// The window shows tmux's pane scrollbars, whose width the layout doesn't include.
    ScrollbarsEnabled,
    /// This lease doesn't hold the window's size, or another lease does.
    NotWindowOwner,
    /// tmux applied a different window size than the request asked for.
    GridNotApplied,
    /// A later output-window change replaced this one before its snapshot was ready.
    OutputSelectionChanged,
    /// tmux refused the command.
    CommandRejected,
    /// tmux refused a command that sets or refreshes the output this client receives.
    VisibilityRejected,
    /// [`TntmuxCore::new_window`] created a window in a replacement session and couldn't remove
    /// it.
    ReplacementWindowNotRemoved,
}

/// A typed failure, with the [`RetryClass`] the core computed for it.
///
/// The app chooses the wording for the operation that failed. Native diagnostic strings and raw
/// stderr never cross the boundary: the only free-form reply text is `Rejected`'s bounded
/// `detail`.
#[derive(Debug, Clone, uniffi::Error)]
pub enum TntmuxError {
    /// A live SSH connection or control stream broke. The core evicts a dead connection, so the
    /// next call reconnects.
    RetryableTransport {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The host couldn't be reached.
    Connect {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The host refused every auth method, or there was no login user.
    Auth {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The host-key trust source couldn't be read, so the connect failed closed.
    HostKeySource {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The writable pin store isn't configured, or a read or change of it failed.
    PinStore {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// tmux sent malformed data, a remote command failed unexpectedly, or a lifecycle change
    /// went unconfirmed.
    Protocol {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// tmux isn't installed on the host.
    TmuxMissing {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The host's tmux is older than 3.2, or its version couldn't be recognized.
    TmuxTooOld {
        /// The formatted `"X.Y"` version reported by `tmux -V`, if recognized.
        found: Option<String>,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The lease is closed, or the core is shut down, suspending, or left unconfirmed by its
    /// last suspension. A suspension or shutdown also ends calls in flight with this error.
    Closed {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// A local failure: local I/O, an unclassified SSH failure, a panic, a call from inside the
    /// core's runtime, or a raw-output registration error.
    Internal {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The window doesn't exist.
    WindowGone {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The pane doesn't exist.
    PaneGone {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The tmux server or session differs from the expected one, or is gone.
    TargetChanged {
        /// When to retry the request.
        retry: RetryClass,
    },
    /// Another request on the same target is still pending.
    Busy {
        /// The specific cause of this failure.
        reason: BusyReason,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// An argument was invalid.
    InvalidArgument {
        /// The specific cause of this failure.
        reason: InvalidArgumentReason,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The core or tmux refused the request.
    Rejected {
        /// The specific cause of this failure.
        reason: RejectionReason,
        /// When to retry the request.
        retry: RetryClass,
        /// Bounded display detail from a tmux control reply: at most 1 KiB of it, trimmed, as
        /// lossy UTF-8. Only `CommandRejected` and `VisibilityRejected` carry it. Show it only
        /// where it's safe to display.
        detail: Option<String>,
    },
    /// A deadline expired.
    Timeout {
        /// The specific cause of this failure.
        reason: TimeoutOperation,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The session doesn't exist, or no tmux server runs. `name` is the session's name when
    /// it's known.
    SessionNotFound {
        /// The session name, if known.
        name: Option<String>,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// A Tailscale SSH check-mode login ended without a confirmed sign-in. Report that the
    /// sign-in didn't finish, and don't show `url`, which is spent.
    CheckReauth {
        /// The expired sign-in URL.
        url: String,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The app's [`CredentialSource`] couldn't hand over a secret the auth chain needed: `lost`
    /// for [`CredentialFailure::Lost`], and otherwise [`CredentialFailure::Busy`].
    CredentialUnavailable {
        /// Whether the user must replace the saved secret.
        lost: bool,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The presented host key has no pin. `contact` is what the first-contact prompt shows.
    HostKeyUnknown {
        /// Details for the first-contact prompt.
        contact: HostKeyFirstContact,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The presented host key differs from the pinned keys.
    HostKeyMismatch {
        /// The host whose key the core rejected.
        host: String,
        /// The SSH port that presented the key.
        port: u16,
        /// The presented key's SSH algorithm.
        algorithm: String,
        /// The pinned keys' fingerprints.
        expected: Vec<String>,
        /// The presented key's fingerprint.
        got: String,
        /// Which trust source held the disagreeing pin.
        #[cfg(feature = "desktop")]
        source: HostKeyTrustSource,
        /// When to retry the request.
        retry: RetryClass,
    },
    /// The presented host key is marked `@revoked`.
    HostKeyRevoked {
        /// The host whose key the core rejected.
        host: String,
        /// The SSH port that presented the key.
        port: u16,
        /// The presented key's SSH algorithm.
        algorithm: String,
        /// The revoked key's SHA-256 fingerprint.
        fingerprint: String,
        /// Which trust source held the `@revoked` entry.
        #[cfg(feature = "desktop")]
        source: HostKeyTrustSource,
        /// When to retry the request.
        retry: RetryClass,
    },
}

impl std::fmt::Display for TntmuxError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl std::error::Error for TntmuxError {}

pub(super) fn map_error(error: CoreError) -> TntmuxError {
    let retry = error.retry_class().into();
    match error {
        CoreError::Transport(error) => map_transport(error, retry),
        CoreError::Remote { failure, .. } => match failure {
            RemoteFailure::AuthFailed => TntmuxError::Auth { retry },
            RemoteFailure::CheckReauth { url } => TntmuxError::CheckReauth { url, retry },
            RemoteFailure::Unreachable => TntmuxError::Connect { retry },
            RemoteFailure::SessionNotFound { name } => TntmuxError::SessionNotFound { name, retry },
            RemoteFailure::NoServer => TntmuxError::SessionNotFound { name: None, retry },
            RemoteFailure::TmuxMissing => TntmuxError::TmuxMissing { retry },
            RemoteFailure::TmuxTooOld { found } => TntmuxError::TmuxTooOld { found, retry },
            RemoteFailure::Other => TntmuxError::Protocol { retry },
        },
        CoreError::SessionNotFound(name) => TntmuxError::SessionNotFound {
            name: Some(name),
            retry,
        },
        CoreError::TargetChanged => TntmuxError::TargetChanged { retry },
        CoreError::WindowGone => TntmuxError::WindowGone { retry },
        CoreError::PaneGone => TntmuxError::PaneGone { retry },
        CoreError::TransportLost(_) => TntmuxError::RetryableTransport { retry },
        CoreError::Protocol(_) => TntmuxError::Protocol { retry },
        CoreError::Closed => TntmuxError::Closed { retry },
        CoreError::Busy(reason) => TntmuxError::Busy {
            reason: match reason {
                CoreBusyReason::Sizing => BusyReason::SizingPending,
                CoreBusyReason::Geometry => BusyReason::GeometryPending,
                CoreBusyReason::Lifecycle => BusyReason::LifecyclePending,
            },
            retry,
        },
        CoreError::Timeout(operation) => TntmuxError::Timeout {
            reason: match operation {
                Deadline::Attach => TimeoutOperation::AttachDeadline,
                Deadline::Register => TimeoutOperation::RegisterDeadline,
                Deadline::Request => TimeoutOperation::RequestDeadline,
                Deadline::ReleaseSizing => TimeoutOperation::ReleaseSizingDeadline,
                Deadline::Lifecycle => TimeoutOperation::LifecycleDeadline,
            },
            retry,
        },
        CoreError::InvalidArgument(argument) => TntmuxError::InvalidArgument {
            reason: match argument {
                InvalidArgument::Grid => InvalidArgumentReason::InvalidGrid,
                InvalidArgument::Name => InvalidArgumentReason::InvalidName,
                InvalidArgument::DividerDisplacement => InvalidArgumentReason::InvalidDisplacement,
                InvalidArgument::PaneSelection => InvalidArgumentReason::InvalidPaneSelection,
            },
            retry,
        },
        CoreError::Rejected(reason) => {
            let (reason, detail) = match reason {
                Rejection::LayoutChanged => (RejectionReason::LayoutChanged, None),
                Rejection::LayoutUnavailable => (RejectionReason::LayoutUnavailable, None),
                Rejection::UnzoomRequired => (RejectionReason::UnzoomRequired, None),
                Rejection::DividerGone => (RejectionReason::DividerGone, None),
                Rejection::DividerNotResizable => (RejectionReason::DividerNotResizable, None),
                Rejection::DividerAtLimit => (RejectionReason::DividerAtLimit, None),
                Rejection::ScrollbarsEnabled => (RejectionReason::ScrollbarsEnabled, None),
                Rejection::NotWindowOwner => (RejectionReason::NotWindowOwner, None),
                Rejection::GridNotApplied => (RejectionReason::GridNotApplied, None),
                Rejection::OutputSelectionChanged => {
                    (RejectionReason::OutputSelectionChanged, None)
                }
                Rejection::Command(bytes) => {
                    (RejectionReason::CommandRejected, reply_detail(&bytes))
                }
                Rejection::Visibility(bytes) => {
                    (RejectionReason::VisibilityRejected, reply_detail(&bytes))
                }
                Rejection::ReplacementWindowNotRemoved => {
                    (RejectionReason::ReplacementWindowNotRemoved, None)
                }
            };
            TntmuxError::Rejected {
                reason,
                retry,
                detail,
            }
        }
    }
}

// Keep raw stderr in the core. Only tmux control-mode replies supply display detail.
fn reply_detail(bytes: &[u8]) -> Option<String> {
    const MAX_DETAIL_BYTES: usize = 1024;
    let text = String::from_utf8_lossy(&bytes[..bytes.len().min(MAX_DETAIL_BYTES)]);
    let detail = text.trim();
    (!detail.is_empty()).then(|| detail.to_owned())
}

fn map_transport(error: TransportError, retry: RetryClass) -> TntmuxError {
    match error {
        TransportError::ConnectionDead => TntmuxError::RetryableTransport { retry },
        TransportError::Unreachable { .. } => TntmuxError::Connect { retry },
        TransportError::Io(_) | TransportError::Backend(_) => TntmuxError::Internal { retry },
        TransportError::HostKeyUnknown { first_contact } => TntmuxError::HostKeyUnknown {
            contact: (*first_contact).into(),
            retry,
        },
        TransportError::HostKeyMismatch {
            host,
            port,
            algorithm,
            expected,
            got,
            #[cfg(feature = "desktop")]
            source,
            #[cfg(not(feature = "desktop"))]
                source: _,
        } => TntmuxError::HostKeyMismatch {
            host,
            port,
            algorithm,
            expected,
            got,
            #[cfg(feature = "desktop")]
            source: source.into(),
            retry,
        },
        TransportError::HostKeyRevoked {
            host,
            port,
            algorithm,
            fingerprint,
            #[cfg(feature = "desktop")]
            source,
            #[cfg(not(feature = "desktop"))]
                source: _,
        } => TntmuxError::HostKeyRevoked {
            host,
            port,
            algorithm,
            fingerprint,
            #[cfg(feature = "desktop")]
            source: source.into(),
            retry,
        },
        TransportError::HostKeySource(_) => TntmuxError::HostKeySource { retry },
        TransportError::CheckReauth { url } => TntmuxError::CheckReauth { url, retry },
        TransportError::CredentialUnavailable { error, .. } => TntmuxError::CredentialUnavailable {
            lost: error == CredentialError::Lost,
            retry,
        },
        TransportError::AuthFailed { .. } | TransportError::NoUser => TntmuxError::Auth { retry },
    }
}

pub(super) fn map_pin_store(_: PinStoreError) -> TntmuxError {
    TntmuxError::PinStore {
        retry: RetryClass::NeedsUser,
    }
}
