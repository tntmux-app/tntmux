//! TNTmux core library.
//!
//! Transport traits and the OpenSSH and russh transports, discovery, host-key
//! verification, and the control-mode protocol client and session model.
//! UI-free and FFI-ready by design.

pub mod client;
pub mod control;
pub mod diagnostics;
#[cfg(feature = "desktop-tools")]
pub mod discovery;
pub mod energy;
pub mod failure;
pub mod hostkey;
pub mod keys;
pub mod ops;
#[cfg(feature = "desktop-tools")]
pub mod ssh_config;
pub mod transport;

/// SSH key and signature types, as the transport's credentials use them.
pub use ssh_key;
