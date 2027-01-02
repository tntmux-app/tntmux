//! Shared terminal emulation over TNTmux's pinned, patched `libvterm`.
//!
//! `vterm_sys` isolates the crate's sole `unsafe` FFI wrapper over the C99 shim (`c/vterm_shim.c`),
//! pinned by `scripts/ci/unsafe_policy.py`. Higher-level damage tracking, scrollback, link
//! tracking, OSC 52 gating, and render snapshots stay in safe Rust modules.

#![deny(missing_docs)]

pub mod damage;
pub mod links;
pub mod osc52;
pub mod scrollback;
pub mod snapshot;
pub mod terminal;
pub mod vterm_sys;

pub use damage::{DamageTracker, DirtyPlan};
pub use links::{LinkSpan, LinkTracker, PromptMark, PromptMarkKind};
pub use osc52::{MAX_CLIPBOARD_CHARS, Osc52Tracker};
pub use scrollback::{
    DEFAULT_MAX_SCROLLBACK, ScrollbackLine, ScrollbackRing, blank_default_cell,
    cells_to_plain_text, cells_to_text_preserving_written_spaces,
};
pub use snapshot::{CursorShape, CursorSnapshot, MouseTrackingLevel, RenderSnapshot, SnapshotRow};
pub use terminal::{SeedState, VtTerminal, WriteOutcome};

#[cfg(test)]
mod damage_tests;
#[cfg(test)]
mod links_tests;
#[cfg(test)]
mod osc52_tests;
#[cfg(test)]
mod scrollback_tests;
#[cfg(test)]
mod terminal_tests;
#[cfg(test)]
mod vterm_sys_tests;
