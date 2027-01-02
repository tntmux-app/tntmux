# macOS milestone plan

This plan tracks the milestones for TNTmux's [macOS app design](design.md).
Milestones 1 through 7 are implemented as an alpha macOS target in `macos/` with
automated Rust, SwiftPM, Metal renderer, and bundle packaging checks on macOS
CI. Interactive hardware energy profiling (`powermetrics` / Instruments) and
Developer ID notarized distribution remain before removing the alpha label.

## Milestones

### Shared Rust VT engine (`tntmux-vt`)

Build TNTmux's shared terminal emulation layer in Rust before starting Swift UI
work so pane output never crosses the FFI per delta.

- **Scope:**
  - Create `crates/tntmux-vt` compiling the single pinned, patched `libvterm`
    sources from `third_party/termlib` (MIT upstream with Apache-2.0 `termlib`
    modifications) and the `libvterm`-scoped patches from
    `android/termlib/patches/series`.
  - Isolate all `libvterm` C calls in one audited wrapper module and update
    `scripts/ci/unsafe_policy.py` to pin both
    `crates/tntmux-ffi/src/raw_output.rs` and `crates/tntmux-vt`'s C wrapper
    with exact `unsafe` counts.
  - Implement safe Rust emulation state around `libvterm` (`answerQueries =
    false`, non-reflow resize matching `vterm_screen_enable_reflow(false)`,
    bounded scrollback, DECSCUSR cursor state, OSC 8/133 links, OSC 52 selection
    callbacks, row-move reuse, soft-wrap spaces, and damage merging) and emit
    compact immutable damaged-row snapshots.
- **Exit criteria:**
  - `cargo test --locked -p tntmux-vt` covers damage merging, full-width
    scrolls, non-reflow resize, alternate screen, DECSCUSR, OSC 8/133, and OSC
    52 isolation and replay suppression.
  - Parity tests pass under ASan and UBSan using
    `scripts/android/libvterm-compare.py`'s deterministic seeded fuzzer
    ([upgrading termlib](../termlib.md#upgrading-termlib)).
  - Throughput benchmark establishes a baseline with zero per-delta FFI calls.

### Swift UniFFI bindings and desktop FFI exports

Expose the desktop core and per-lease `tntmux-vt` snapshot interface to Swift
through the existing UniFFI boundary
([ADR 0002](../adr/0002-use-a-typed-uniffi-boundary.md)).

- **Scope:**
  - Add `staticlib` output and feature-gated desktop dependencies
    (`desktop-tools`, `tntmux-vt`) to `crates/tntmux-ffi` without growing
    Android's `.so` libraries.
  - Add `scripts/macos/gen-bindings.sh` to build `libtntmux_ffi.a` for
    `aarch64-apple-darwin` and run `uniffi-bindgen generate --library <path>
    --language swift`, emitting untracked Swift bindings, C header, and
    `module.modulemap` under `target/`.
  - Wire `tntmux-ffi`'s per-lease delivery task (outside `tntmux-core` session
    actors) to feed seed captures and live `EventReceiver` deltas into
    `tntmux-vt`, exposing coalesced dirty signals, damaged-row snapshot reads,
    scrollback/selection/accessibility queries, and live OSC 52 events on
    `SessionHandle`.
  - Expose macOS Tailscale CLI discovery (`Tailscale.app`/Homebrew/`PATH`),
    `ChainVerifier` (updating
    [host keys and authentication](../security/host-keys-and-auth.md) and
    [ARCHITECTURE.md](../../ARCHITECTURE.md#security-model) for macOS TOFU),
    explicit `IdentityAgent` socket configuration, and read-only `~/.ssh/config`
    host-alias lookup.
- **Exit criteria:**
  - Rust unit and scripted-client tests prove per-lease isolation, event
    watermarks, resync after overflow, and verifier precedence (`Mismatch` and
    `Revoked` terminal with trust-source attribution).
  - A minimal Swift test harness links `libtntmux_ffi.a`, connects over loopback
    `sshd` running `tmux -C`, and reads damaged-row snapshots without memory
    leaks.

### SwiftPM workspace, policy gates, and macOS CI

Establish the build, bundle packaging, and CI gates before writing UI code so
every later pull request gets automated verification.

- **Scope:**
  - Create `macos/Package.swift` with `TntmuxFFI` (bridging the generated C
    module and `libtntmux_ffi.a`), `TntmuxModel`, `TntmuxWorkspace`,
    `TntmuxRenderer`, and `TntmuxApp` targets.
  - Add `scripts/macos/build-app.py` to assemble standalone `.app` bundles for
    `com.tntmux.dev` (development, emerald icon, ad-hoc signed) and `com.tntmux`
    (release, indigo icon).
  - Update `scripts/ci/feedback.py`, `scripts/ci/public_feedback.py`, and
    `scripts/check-repo-policy.py` to classify `macos/` paths cleanly, allow a
    path-filtered pinned `macos-*` CI lane in `ci.yml`, check Swift formatting
    and wakeup APIs (`CVDisplayLink`/`CADisplayLink`), and reject unpinned Swift
    packages if any are added later.
- **Exit criteria:**
  - `swift test` and `scripts/macos/build-app.py` pass on Apple Silicon macOS
    15+.
  - Android-only pull requests never trigger macOS CI jobs, and `macos/`-only
    pull requests never trigger Android APK builds.
  - `scripts/dev/check.py` passes with macOS policy checks enabled.

### Demand-driven Metal and CoreText renderer

Deliver the GPU terminal renderer and verify its idle-power and frame-time
budgets early, before UI complexity accumulates.

- **Scope:**
  - Implement `TntmuxRenderer` on `CAMetalLayer` with instanced background,
    glyph, and decoration pipelines plus dirty-row slot uploads and unscaled
    `Following`-state geometry.
  - Implement the `CoreText` glyph rasterizer and monochrome/RGBA texture
    atlases with Retina `backingScaleFactor`, fallback fonts, CJK wide glyphs,
    emoji, box drawing, and LRU eviction.
  - Implement cursor styles (steady and 15-second blinking) and selection
    highlights with zero idle display links.
- **Exit criteria:**
  - Headless Metal/CoreText unit tests verify cell geometry, dirty-row reuse,
    and zero frame draws while idle.
  - Interactive and flood benchmarks record frame times and idle CPU/GPU wakeups
    under Instruments / `powermetrics`.

### Single-window live session and native macOS input

Prove end-to-end daily usability for one remote tmux window in a native macOS
window.

- **Scope:**
  - Build standalone `NSWindow` hosting `TntmuxTerminalView` (`tabbingMode =
    .disallowed`) with multi-pane layouts, local pane focus, and draggable pane
    dividers.
  - Implement hardware keyboard dispatch, `NSTextInputClient` IME support,
    configurable Option-as-Meta, tmux prefix chords, trackpad/mouse scrolling,
    mouse protocol forwarding (`.mouseMoved` enabled only on key windows with
    motion tracking), native text selection, bracketed paste, and ADR 0008 OSC
    52 clipboard writes with `org.nspasteboard.ConcealedType`.
  - Wire direct window resize (`cols × rows`, 250 ms debounce), `Cmd+`/`-`/`0`
    font scaling, flow-control **Throttled / Resume** indicator, and minimal
    Connections, Host Editor, and source-aware TOFU / Mismatch trust sheets.
- **Exit criteria:**
  - Swift unit tests cover key encoding, prefix chords, selection geometry,
    resize clamping, and OSC 52 gating.
  - End-to-end smoke against a live SSH host verifies attach, typing, IME
    composition, pane splits, scrollback, resize, and flow-control recovery.

### Multi-window persistence, hover sizing, and power lifecycle

Complete TNTmux's core differentiating behavior on macOS: persistent
multi-window auto-reconnect, background hover sizing, and battery-safe
occlusion/sleep handling.

- **Scope:**
  - Implement durable host catalog and open-window persistence, macOS Keychain
    key/password storage, `SSH_AUTH_SOCK` and `IdentityAgent` auth, async
    password prompts, checked session-identity restore, and Dock persistence
    when the last window closes.
  - Implement the hover-and-focus sizing state machine
    ([ADR 0010](../adr/0010-macos-hover-window-sizing.md)): `.activeAlways`
    enter/exit tracking with top-most window hit-test, 200 ms debounce,
    hover-or-key pin hold, passive `SessionHandle::claim_window` edit ownership,
    configurable release grace, policy settings, and per-window **Fit to
    window** / **Follow window size** overrides.
  - Wire `NSWindow.occlusionState` (5-second output pause grace), Space/minimize
    release, display-sleep/screen-lock release, system sleep/wake recovery
    within 2 seconds, and clean `Cmd+Q` drain.
- **Exit criteria:**
  - Pure Swift state-machine tests cover every hover, hit-test, focus,
    occlusion, display-sleep, screen-lock, sleep, and override transition
    without real-time sleeps.
  - Multi-client proofs confirm macOS background hover claims size without
    stealing keyboard focus and releases cleanly so Android or another SSH
    client retakes size without contention.

### Native macOS polish, cross-platform backup, diagnostics, and release

Bring the macOS app to public release quality alongside Android.

- **Scope:**
  - Complete native macOS menu bar, SwiftUI Settings window, on-demand VoiceOver
    `NSAccessibility` support, and dark/light macOS chrome with dark terminal
    surfaces.
  - Implement `tntmux-config` JSON schema 1 Backup & restore (Merge and Replace
    modes) honoring Android's inner schemas, enum values, SHA-256
    `hostFingerprint`, and password-ID safety rules, with shared cross-platform
    golden fixtures.
  - Implement offline Tier 1 / opt-in Tier 2 **Support** diagnostics, `.ips`
    DiagnosticReports crash scanner + Rust panic capture (with Tier 1 path/host
    sanitization and `isExcludedFromBackup = true`), zero-SDK opt-in Sentry
    client (`tntmux-macos/1.0`, Mach-O `debug_meta.images`, shared `tntmux`
    project), and `scripts/macos/upload-sentry-symbols.py` for `.dSYM` bundles.
  - Add Developer ID signing, Apple notarization, and release scripts producing
    signed `.dmg` / `.zip` artifacts alongside `THIRD_PARTY_NOTICES.txt`
    ([releasing](../releasing.md)), and run a full energy and soak verification.
- **Exit criteria:**
  - Round-trip `tntmux-config` fixtures pass between Android and macOS with zero
    secret leakage.
  - Signed and notarized `.dmg` installs and runs cleanly on a clean Apple
    Silicon macOS 15+ machine, side by side with `com.tntmux.dev`.
  - Idle, active-output, and sleep/wake energy measurements meet the
    [performance and battery bar](../../ARCHITECTURE.md#performance-and-battery).

## Post-v1 follow-ups

These items stay out of the initial macOS release and plug cleanly into the
architecture afterward:

- Universal (`arm64` + `x86_64`) macOS release binaries.
- Local macOS tmux sessions via a direct pipe `Transport` without SSH.
- Homebrew cask distribution.
- Optional menu-bar status item for quick window switching.
- Adopting `crates/tntmux-vt` on Android once macOS proves it in daily use (and
  retiring `crates/tntmux-ffi/src/raw_output.rs`).
