//! UniFFI bindings over `CoreClient`, the client's service in `tntmux-core`.
//!
//! The crate owns a Tokio runtime and translates records, errors, and events. The core owns
//! connection pooling, session actors, snapshots, event ordering, backpressure, and
//! lifecycle. This crate never parses control-mode output, builds tmux commands, diffs model
//! state, or keeps a second session model.
//!
//! UniFFI generates the Kotlin bindings, in the `com.tntmux.ffi` package, from the metadata in
//! the built library, and copies each exported item's rustdoc into its KDoc. This module doc
//! stays in Rust, so each rule here that Kotlin callers need is also on an item. Function,
//! method, and field names become lower camel case in Kotlin, and the objects' interfaces are
//! `TntmuxCoreInterface` and `SessionHandleInterface`. To review a change to an export,
//! generate the bindings at both revisions with `scripts/jvm/gen-bindings.sh` and compare the
//! public declarations under `target/uniffi-kotlin/`.
//!
//! # Threading
//!
//! - Methods are blocking facades over the core's runtime, and no `async` crosses the boundary.
//!   Call a method that can wait off the UI thread.
//! - A blocking method called from inside the runtime, such as from a callback, fails with
//!   [`TntmuxError::Internal`] instead of blocking.
//! - Callbacks must return promptly and must never call into the core. A callback's panic or
//!   exception is caught at the dispatch boundary.
//! - Dropping an object never blocks on the runtime, so a finalizer can drop one on any thread.
//!
//! # Events
//!
//! - The core numbers each change to a session's model after making it, so sequence numbers
//!   increase within a session. A listener's sequence numbers skip the events it doesn't get.
//! - Each event also carries `previous_sequence`: the sequence of the event this listener
//!   received before it, or 0 for none. A `previous_sequence` newer than the listener's baseline
//!   means that a delivered event is missing.
//! - Events can arrive before the lease's first snapshot. Buffer them, install the snapshot,
//!   discard the buffered events at or below its [`watermark`](SessionSnapshot::watermark), and
//!   then apply only later events.
//! - Each listener has its own non-blocking queue of at most 256 events or 4 MiB. A listener
//!   that falls behind gets [`EventListener::on_resync_required`] in place of the events it
//!   missed, so a slow or failing listener never stalls its session actor, other listeners, or
//!   other SSH channels.
//! - Closing a lease stops new events, delivers the events and resync markers already queued,
//!   and then delivers [`EventListener::on_closed`]. A forced shutdown can stop delivery before
//!   the queue drains.
//!
//! # Errors
//!
//! A method that can fail returns a typed error, usually [`TntmuxError`], which carries the
//! [`RetryClass`] that the core computes once. Native diagnostic strings and raw stderr stay in
//! Rust, and panics never cross the boundary.

#![deny(missing_docs)]
#![allow(
    clippy::result_large_err,
    reason = "UniFFI error payloads are value records, and a boxed first-contact verdict would be \
              unsupported at the language boundary"
)]

mod core;
mod credentials;
#[cfg(feature = "desktop")]
mod desktop;
mod diagnostics;
mod errors;
mod events;
mod keys;
mod raw_output;
mod records;
mod runtime;
mod session;
#[cfg(feature = "desktop")]
mod vt_lease;

#[cfg(test)]
mod core_tests;
#[cfg(test)]
mod credentials_tests;
#[cfg(feature = "desktop")]
#[cfg(test)]
mod desktop_tests;
#[cfg(test)]
mod diagnostics_tests;
#[cfg(test)]
mod errors_tests;
#[cfg(test)]
mod events_tests;
#[cfg(test)]
mod fixtures_tests;
#[cfg(test)]
mod keys_tests;
#[cfg(test)]
mod raw_output_tests;
#[cfg(test)]
mod runtime_tests;
#[cfg(test)]
mod session_tests;
#[cfg(feature = "desktop")]
#[cfg(test)]
mod vt_lease_tests;

pub use crate::core::TntmuxCore;
pub use crate::credentials::{CredentialFailure, CredentialSource, KeyHolding, SavedKey};
#[cfg(feature = "desktop")]
pub use crate::desktop::{DesktopCoreConfig, SshConfigHostRecord, TailscalePeer, parse_ssh_config};
pub use crate::diagnostics::{DiagnosticListener, install_diagnostic_listener};
#[cfg(feature = "desktop")]
pub use crate::errors::HostKeyTrustSource;
pub use crate::errors::{
    BusyReason, InvalidArgumentReason, RejectionReason, RetryClass, TimeoutOperation, TntmuxError,
};
pub use crate::events::{
    CloseReason, EventListener, SignInListener, StructureEvent, StructureKind,
};
pub use crate::keys::{
    GeneratedKey, ImportedKey, ImportedKeyMaterial, KeyImportError, ed25519_public_key_line,
    generate_ed25519_key, parse_private_key, public_key_fingerprint,
};
pub use crate::records::energy::{
    EnergyConnectionEnd, EnergyFailureCount, EnergyHost, EnergyKindCounts, EnergyNotification,
    EnergySnapshot,
};
pub use crate::records::hosts::{CoreConfig, HostConfig, HostKeyFirstContact, HostPin};
pub use crate::records::sessions::{
    ClientSize, CreatedTarget, ExecResult, SessionIdentity, SessionInfo, SessionWindows, WindowInfo,
};
pub use crate::records::snapshots::{
    CursorState, CursorStyle, MouseMode, MouseTracking, PaneCommand, PaneDivider, PaneMetadata,
    PaneSnapshot, SessionSnapshot, WindowGrid, WindowSnapshot,
};
pub use crate::session::SessionHandle;
#[cfg(feature = "desktop")]
pub use crate::vt_lease::{
    VT_CELL_STRIDE, VtCursorShape, VtCursorSnapshot, VtEventListener, VtLinkSpan, VtMouseTracking,
    VtPaneLayout, VtPromptMark, VtPromptMarkKind, VtRenderSnapshot, VtScrollbackRow,
    VtSessionLayout, VtSnapshotRow, VtWindowLayout, vt_cell_stride,
};

uniffi::setup_scaffolding!();
