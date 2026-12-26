//! Test fixtures that drive the transport port without SSH, tmux, or Docker, and the tasks and real-time waits that
//! tests share.

pub mod enter_gap;
pub mod input;
pub mod live;
pub mod ops;
mod script;
mod task;
pub mod terminal;
pub mod tmux;
pub mod transport_suite;

pub use script::{Call, Connect, Gate, Pause, ScriptedTransport, Step, gate};
pub use task::{Cancelled, TestTask, spawn};

/// The comment on a test device key, as supplied by the Android app.
pub const DEVICE_KEY_COMMENT: &str = "tntmux-android";
