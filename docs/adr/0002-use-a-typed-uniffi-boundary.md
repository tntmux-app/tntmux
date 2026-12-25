# Use UniFFI and keep session state in Rust

- Status: Accepted
- Date: 2026-07-18

## Context

Android needs one typed client boundary over the shared Rust core. The boundary
must carry the session state, notifications, and trust decisions without
duplicating the protocol in Kotlin.

## Decision

Use UniFFI proc macros under the scoped MPL-2.0 allowance in the
[dependency rules](../practices/dependencies.md#licenses). The FFI owns the
Tokio runtime, and translates records, events, and typed errors. On 2026-07-20
the contract added the complete lifecycle and typed first-contact trust. On
2026-07-21 it added reusable suspension. On 2026-10-18 it added one documented
unsafe seam for direct pane output.

## Consequences

The bindings are generated. The [FFI contract](../ffi.md) specifies ownership,
threading, event order, and the optional raw-output path. The
[host-key and auth policy](../security/host-keys-and-auth.md) specifies the
trust boundary. No other source may introduce unsafe code.
