//! Control-mode protocol core (docs/control-mode.md).
//!
//! Sans-I/O: no module here does I/O or runs tmux. Callers feed in the
//! bytes of `tmux -C` stdout, and write the command lines the modules
//! return to its stdin.
//!
//! - [`frame`] splits the output stream into typed events.
//! - [`commands`] pairs each reply with the command it answers.
//! - [`model`] attaches to a session, seeds it, and keeps its model of
//!   windows, panes, layouts, and pane content.
//! - [`layout`] parses tmux's layout strings into pane trees.
//! - [`input`] encodes keys, paste, and mouse events as `send-keys -H`
//!   commands.
//! - [`passthrough`] unwraps an OSC 52 copy from tmux's passthrough, and
//!   drops every other passthrough payload.

pub mod commands;
pub mod frame;
pub mod input;
pub mod layout;
pub mod model;
pub mod passthrough;
