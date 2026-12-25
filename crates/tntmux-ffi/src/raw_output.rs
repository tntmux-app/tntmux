//! Pane output to the app without uniffi's callback marshalling: the workspace's one
//! exception to `unsafe_code = "deny"` (docs/rendering.md, "The `unsafe` exception").
//! `scripts/ci/unsafe_policy.py` pins how many `unsafe` uses this module has, refuses
//! them anywhere else, and allows the registration call only from the app's
//! `RawPaneOutput`.
//!
//! Through uniffi's callback interface, JNA builds a `Structure` by reflection for
//! every pane delta and uniffi then lifts its bytes. Instead the app registers one
//! C-ABI function, a JNA callback it keeps for the whole process, and each pane delta
//! of a session opened with an output lease reaches it as fixed-width integers and a
//! borrowed byte range. Other events keep the uniffi listener.
//!
//! Invariants each `unsafe` below relies on:
//! 1. A registered address is a function of exactly [`RawDeltaFn`]'s C signature that
//!    lives for the whole process (the app's static JNA callback). Zero is refused, and
//!    a core takes one registration.
//! 2. `data` is valid for `len` bytes, unchanged, for the whole call: it borrows the
//!    delta, which outlives the call.
//! 3. Calls happen only on a session's dispatch task, in sequence order, and a lease
//!    token is issued once (the app's process-wide counter).
//! 4. The callback never calls into the core (the listener contract), and no Java
//!    exception unwinds through native frames: JNA catches them, and the app's
//!    callback catches its own first so no delta is lost silently.
#![allow(
    unsafe_code,
    reason = "the crate's one unsafe module, under the contract above"
)]

use std::sync::OnceLock;

/// The app's delivery function: lease token, pane id, sequence, previous sequence,
/// then the delta's bytes as a pointer and a length.
pub(crate) type RawDeltaFn = unsafe extern "C" fn(
    lease: u64,
    pane: u64,
    sequence: u64,
    previous: u64,
    data: *const u8,
    len: u64,
);

// The address arrives as a 64-bit integer; only 64-bit targets are built.
const _: () = assert!(size_of::<usize>() == size_of::<u64>());

#[derive(Debug, PartialEq, Eq)]
pub(crate) enum RawOutputError {
    ZeroAddress,
    AlreadyRegistered,
    NotRegistered,
}

impl std::fmt::Display for RawOutputError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::ZeroAddress => "raw output needs a callback address",
            Self::AlreadyRegistered => "raw output is already registered",
            Self::NotRegistered => "raw output is not registered",
        })
    }
}

/// One core's raw output: its registered callback.
#[derive(Default)]
pub(crate) struct RawOutput {
    callback: OnceLock<RawDeltaFn>,
}

impl RawOutput {
    /// Takes the app's callback (invariant 1), once.
    pub(crate) fn register(&self, address: u64) -> Result<(), RawOutputError> {
        if address == 0 {
            return Err(RawOutputError::ZeroAddress);
        }
        // SAFETY: invariant 1: the address is the app's process-lifetime callback with
        // RawDeltaFn's exact signature. Converting it creates no reference and calls nothing.
        let callback = unsafe {
            std::mem::transmute::<*const (), RawDeltaFn>(std::ptr::with_exposed_provenance(
                address as usize,
            ))
        };
        self.callback
            .set(callback)
            .map_err(|_| RawOutputError::AlreadyRegistered)
    }

    /// Accepts a session's lease token: 0 keeps uniffi delivery, others need a registered
    /// callback. Tokens are unique by invariant 3; sessions opening at once may bind them
    /// in any order.
    pub(crate) fn bind(&self, lease: u64) -> Result<u64, RawOutputError> {
        if lease != 0 && self.callback.get().is_none() {
            return Err(RawOutputError::NotRegistered);
        }
        Ok(lease)
    }

    /// Hands one delta to the callback; false, having called nothing, when none is registered.
    pub(crate) fn deliver(
        &self,
        lease: u64,
        pane: u64,
        sequence: u64,
        previous: u64,
        bytes: &[u8],
    ) -> bool {
        let Some(callback) = self.callback.get() else {
            return false;
        };
        // SAFETY: invariant 1 makes `callback` a live function of this signature; invariant 2
        // holds because `bytes` is borrowed for the call; deliver runs on the session's
        // dispatch task in order (invariant 3); the callback neither re-enters the core nor
        // unwinds (invariant 4).
        unsafe {
            callback(
                lease,
                pane,
                sequence,
                previous,
                bytes.as_ptr(),
                bytes.len() as u64,
            )
        };
        true
    }
}

#[cfg(test)]
pub(super) mod test_callback {
    use crate::fixtures_tests::RECEIVED;

    extern "C" fn record(
        lease: u64,
        pane: u64,
        sequence: u64,
        previous: u64,
        data: *const u8,
        len: u64,
    ) {
        // SAFETY: invariant 2: deliver passes a live slice's pointer and length (dangling but
        // aligned and non-null when empty, which a zero-length slice allows).
        let bytes = unsafe { std::slice::from_raw_parts(data, len as usize) }.to_vec();
        RECEIVED
            .lock()
            .unwrap()
            .push((lease, pane, sequence, previous, bytes));
    }

    pub(crate) fn address() -> u64 {
        record as *const () as usize as u64
    }
}
