# Build the macOS app with Rust emulation and Metal rendering

- Status: Accepted (alpha)
- Date: 2027-01-02

## Context

TNTmux expands to macOS as an alternate build target in the main repository
alongside Android. A macOS client shares the same core goals as Android: saved
connections, automatic reconnect, tmux-authoritative session state, low battery
usage, and high rendering throughput.

Unlike Android, macOS presents each tmux window as a standalone native window
rather than a tile on a virtual canvas. Android's terminal emulator
(`connectbot/termlib`) is Kotlin and JNI, so macOS needs a native emulation and
rendering stack that keeps TNTmux's MIT/Apache-2.0/BSD/ISC license boundary,
matches Android's `libvterm` control-mode semantics, avoids per-delta FFI
overhead, and eliminates idle GPU or CPU wakeups.

## Decision

Build the macOS app under `macos/` in Swift (`AppKit` for terminal windows and
input, `SwiftUI` for settings and management sheets) over the shared Rust
workspace (`tntmux-core`, `tntmux-vt`, and `tntmux-ffi` via UniFFI Swift
bindings):

- **Shared `libvterm` in Rust (`tntmux-vt`).** Compile TNTmux's single pinned,
  patched `libvterm` (MIT upstream with Apache-2.0 `termlib` modifications and
  TNTmux's `libvterm` patches) inside a new Rust crate. `tntmux-ffi`'s per-lease
  consumer feeds seed captures and live `EventReceiver` deltas into per-pane
  `VtTerminal` instances inside Rust—keeping `tntmux-core` pure safe Rust,
  preserving per-lease isolation, and avoiding per-delta FFI crossings while
  Swift pulls compact damaged-row snapshots on demand.
- **Demand-driven Metal and CoreText renderer.** Draw each tmux window's panes
  and dividers on one `CAMetalLayer` using instanced Metal pipelines and a
  CoreText glyph atlas. Never run an idle display link; schedule frames only on
  damaged snapshots, user input, resizes, or an active 15-second cursor blink.
- **Standalone macOS windows without tabbing.** Each tmux window maps to one
  standalone `NSWindow` (`tabbingMode = .disallowed`). Closing the last window
  keeps the app in the Dock with zero active SSH leases.
- **In-process SSH and desktop trust chain.** Use `RusshTransport` (with
  `SSH_AUTH_SOCK` and explicit `IdentityAgent` socket support, macOS Keychain
  credentials, and read-only `~/.ssh/config` aliases), `ChainVerifier`
  (`TailnetVerifier` when the local Tailscale CLI is installed and running, then
  one `KnownHostsVerifier` over read-only `~/.ssh/known_hosts` and an app-owned
  TOFU pin store), and local `TailscaleDiscovery` with optional API token
  fallback. Remote SSH hosts ship first; a local tmux pipe transport stays
  deferred behind the existing `Transport` trait.
- **Pragmatic Rust and Swift boundary.** Keep transport, control mode, session
  actors, host-key verification, discovery, energy counters, and terminal
  emulation in Rust; keep macOS window lifecycle, hover/focus tracking, input,
  and Metal rendering in Swift; move pure shared codecs (such as `tntmux-config`
  JSON backup and prefix-chord tables) into Rust incrementally without churning
  Android.
- **Targets, distribution, and diagnostics.** Target Apple Silicon (`arm64`)
  first on macOS 15+, distributed directly outside the Mac App Store (ad-hoc
  signing during early milestones; Developer ID signing and notarization before
  public release). Provide side-by-side `com.tntmux` (release, indigo icon) and
  `com.tntmux.dev` (development, emerald icon) bundles, and mirror Android's
  zero-SDK opt-in Sentry crash reporter against the shared `tntmux` Sentry
  project.

## Consequences

- `crates/tntmux-vt` introduces a second isolated, audited C-FFI `unsafe` module
  alongside Android's existing `crates/tntmux-ffi/src/raw_output.rs` exception;
  a reviewed update to `scripts/ci/unsafe_policy.py` generalizes its single-file
  pin to an explicit per-module allowlist until Android adopts `tntmux-vt` and
  retires `raw_output.rs`. Every other Rust file keeps `unsafe_code = "deny"`.
- Enabling macOS TOFU updates
  [host keys and authentication](../security/host-keys-and-auth.md) and
  [the security model](../../ARCHITECTURE.md#security-model) in the same pull
  request, and `tntmux-ffi` feature-gates macOS-only dependencies so Android
  `.so` binaries stay unchanged.
- Adding macOS CI extends `scripts/check-repo-policy.py`,
  `scripts/ci/feedback.py`, and `scripts/ci/public_feedback.py` to allow
  path-filtered pinned `macos-*` GitHub-hosted runners alongside `ubuntu-24.04`
  and to enforce Swift formatting, wakeup-API guards, and lockfile checks under
  [dependency rules](../practices/dependencies.md).
- See the [macOS design](../macos/design.md),
  [macOS milestone plan](../macos/plan.md),
  [rendering pipeline](../rendering.md), and
  [performance policy](0007-preserve-performance.md).
