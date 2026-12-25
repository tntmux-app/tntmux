//! Test fixtures that drive the transport port without SSH, tmux, or Docker, and the tasks and real-time waits that
//! tests share.

pub mod input;
pub mod live;
mod script;
mod task;
pub mod terminal;
pub mod tmux;

pub use script::{Call, Connect, Gate, Pause, ScriptedTransport, Step, gate};
pub use task::{Cancelled, TestTask, spawn};

/// The comment on a test device key, as supplied by the Android app.
pub const DEVICE_KEY_COMMENT: &str = "tntmux-android";
