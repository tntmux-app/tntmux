//! Shared terminal emulation over TNTmux's pinned, patched `libvterm`.
//!
//! `vterm_sys` isolates the crate's sole `unsafe` FFI wrapper over the C99 shim (`c/vterm_shim.c`),
//! pinned by `scripts/ci/unsafe_policy.py`. Higher-level damage snapshots, scrollback, link
//! tracking, and OSC 52 gating stay in safe Rust modules built on top of [`vterm_sys`].

#![deny(missing_docs)]

pub mod vterm_sys;

#[cfg(test)]
mod vterm_sys_tests;
