# The FFI contract

The Android app reaches the Rust core through `tntmux-ffi`, a UniFFI boundary
whose Kotlin bindings `:ffi` generates at build time
([ADR 0002](adr/0002-use-a-typed-uniffi-boundary.md)). This doc gives the
boundary's rules: who owns what, how leases and events behave, which threads
calls and callbacks run on, and how errors and raw output cross.
[ARCHITECTURE.md](../ARCHITECTURE.md#ffi-contract) says where each export lives.

Each export documents its UniFFI interface. JNA is the bindings' runtime.
Generated record properties are read-only. A byte array still follows the
ownership rules of the call that passes it.

## Ownership

`CoreClient` owns connection pooling, session actors, snapshots, event order,
backpressure, and lifecycle. `tntmux-ffi` owns a Tokio runtime, and translates
records, errors, and typed events. It never parses control-mode output, builds
tmux commands, or keeps a session model of its own.

## Leases

Each tile holds a lease on a session actor. One actor owns each control stream.
Two tiles on one session get independent leases, and two sessions on one host
share the SSH connection over separate channels. Releasing one lease never
affects another; the last one detaches the client. Suspend and shutdown close
every lease at once, then drain them under one deadline.

## Event order

Each session numbers its events after it changes its model. A snapshot carries a
watermark, and a lease applies only events numbered after it. Each listener has
its own bounded queue, 256 events or 4 MiB, so a slow listener never stalls its
session or another listener. A listener that overflows its queue gets a resync
request, and fetches a fresh snapshot. A lease closes only after the events
queued before the close. A tile ignores events about other windows, but a
sequence gap, an unknown target, or a resync request makes it take a fresh
snapshot.

## Threading

Exports are blocking calls over the core's runtime; no async crosses the
boundary. Callers move calls that can wait off the main thread. Events arrive on
Tokio worker threads. Callbacks must return promptly and never call back into
the core. The facade contains listener panics and exceptions, and refuses
re-entry. Dropping a handle never blocks on the runtime.

## Errors

Rust classifies each failure once, as transient, needing the user, or fatal, and
`TntmuxError` carries that class with the typed failure. Raw stderr and native
diagnostic strings stay in Rust.

## Raw output

Pane output skips UniFFI's callback marshalling through one C function, the
workspace's only `unsafe` code
([rendering](rendering.md#output-across-the-ffi)).

## Changing the contract

A PR that changes an export shows the change in the generated Kotlin API
([CONTRIBUTING.md](../CONTRIBUTING.md#build-test-and-review)).

## The native library

The Android build runs cargo-ndk for each ABI with `:ffi`'s pinned NDK, and
packs the library into an AAR. A debuggable build from Android Studio builds
only the device's ABI. The host tests use a host build of the same library.
