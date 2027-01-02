# macOS app design

This document specifies the architecture, behavior, performance invariants, and
open source boundaries for TNTmux's alpha macOS build target implemented under
`macos/`. It accompanies [ADR 0009](../adr/0009-macos-app-architecture.md),
[ADR 0010](../adr/0010-macos-hover-window-sizing.md), and the
[macOS milestone plan](plan.md).

## Goals and scope

The macOS app shares TNTmux's core product model: saved SSH hosts, automatic
reconnect, checked session identity, and tmux-authoritative sessions and pane
layouts. It adapts presentation, window management, sizing, and input to native
macOS conventions while keeping Android's performance and battery discipline
([ADR 0007](../adr/0007-preserve-performance.md)).

| Capability        | Android                                  | macOS design                                                         |
| ----------------- | ---------------------------------------- | -------------------------------------------------------------------- |
| Window model      | Freeform tiles on one virtual GL desktop | Standalone native `NSWindow` per tmux window, no tabbing             |
| Size claiming     | Focus, prominence, or always-pinned      | Background pointer hover (`.activeAlways`) or key-window focus       |
| Window resize     | Independent grid or scaled content       | Direct `cols × rows` from window bounds and font size                |
| Terminal emulator | Kotlin `termlib` over `libvterm`         | Shared Rust `tntmux-vt` over the same pinned `libvterm`              |
| GPU renderer      | OpenGL ES on one `SurfaceView`           | Demand-driven Metal (`CAMetalLayer`) + CoreText glyph atlas          |
| SSH credentials   | Android Keystore and encrypted store     | `SSH_AUTH_SOCK`, `IdentityAgent`, Keychain, optional `~/.ssh/config` |
| Host trust        | App-owned TOFU `host_pins`               | `ChainVerifier`: Tailscale CLI, `~/.ssh/known_hosts`, then TOFU pins |
| Backup & restore  | `tntmux-config` JSON (schema 1)          | Compatible `tntmux-config` JSON (schema 1) import and export         |

Mobile-specific features are intentionally omitted on macOS: the virtual
pan/zoom canvas, phone gestures, on-screen extra-keys bar, soft-keyboard IME
workarounds, and mobile program plugins. Local non-SSH macOS tmux sessions are
out of scope for the initial release and plug into the existing `Transport`
trait later.

## Architecture

The macOS target lives in `macos/` inside the main repository alongside
`crates/` and `android/`. Core networking, protocol handling, session ownership,
and terminal emulation stay in Rust; macOS windowing, input, native UI, and
Metal rendering live in Swift.

```text
Swift AppKit windows + SwiftUI sheets (macos/)
  → TntmuxRenderer (demand-driven Metal + CoreText atlas)
  → TntmuxWorkspace (window coordinator, hover/focus sizing, sleep/occlusion)
  → UniFFI Swift bindings (TntmuxFFI)
  → crates/tntmux-ffi (Tokio runtime, per-lease VT consumer, Swift/Kotlin exports)
      ├── crates/tntmux-vt (pinned libvterm, damage tracking, snapshots)
      └── crates/tntmux-core (pure safe Rust: RusshTransport, control mode, actors)
          → SSH exec channel → remote tmux -C → tmux server
```

### Rust workspace changes

- **`crates/tntmux-vt` (new crate).** Compiles TNTmux's single pinned, patched
  `libvterm` from `third_party/termlib` (MIT upstream with Apache-2.0 `termlib`
  modifications) plus the `libvterm`-scoped patches from
  `android/termlib/patches/series` using direct C compiler invocation or a
  vetted, pinned `cc` build dependency. Android's Kotlin/C++ wrapper behaviors
  (`answerQueries = false`, non-reflow resize matching
  `vterm_screen_enable_reflow(false)`, bounded 1,000-line seed plus live
  scrollback, DECSCUSR cursor state, OSC 8/133 link rows, OSC 52 selection
  callbacks, row-move reuse, and soft-wrap spaces) live in safe Rust inside
  `tntmux-vt`.
- **Per-lease consumer and snapshot export.** `tntmux-ffi`'s per-lease delivery
  task—not `tntmux-core`'s shared session actor—feeds seed captures
  (`seed_rows`, `CursorState`, and trailing deltas) and live `EventReceiver`
  pane deltas into per-pane `VtTerminal` instances inside Rust. This keeps
  `tntmux-core` pure safe Rust, preserves per-lease isolation and watermark
  resyncs ([the FFI contract](../ffi.md)), avoids stalling shared actors or
  tripping the 20-second reply watchdog, and eliminates per-delta FFI crossings.
  When output lands, Rust emits one coalesced dirty signal per lease; Swift
  fetches an immutable compact snapshot containing only changed rows, packed
  cell attributes, UTF-8 clusters, colors, cursor state, and scrollback metrics.
- **Audited `unsafe` boundary.** One isolated FFI wrapper module inside
  `crates/tntmux-vt` binds to `libvterm`'s C API, forming a second pinned
  `unsafe` exception alongside Android's existing
  `crates/tntmux-ffi/src/raw_output.rs`
  ([the `unsafe` exception](../rendering.md#the-unsafe-exception)). A reviewed
  update to `scripts/ci/unsafe_policy.py` pins each allowed module's exact
  `unsafe` count until Android adopts `tntmux-vt` and retires `raw_output.rs`;
  every other Rust file keeps `unsafe_code = "deny"`.
- **`crates/tntmux-ffi` additions.** Adds `staticlib` output for
  `aarch64-apple-darwin`, library-mode UniFFI Swift binding generation
  (`uniffi-bindgen generate --library <path> --language swift`, untracked under
  `target/` with its generated C header and `module.modulemap`), feature-gated
  desktop dependencies (`desktop-tools` and `tntmux-vt`, kept off Android's
  `.so` builds), `tntmux-vt` snapshot/scrollback/selection/accessibility handles
  per lease, `TailscaleDiscovery`, `ChainVerifier`, explicit SSH agent-socket
  configuration, and read-only `~/.ssh/config` host-alias inspection.
- **Incremental shared logic.** Pure domain pieces that serve both platforms
  cleanly—such as `tntmux-config` JSON schema validation and tmux prefix-chord
  tables—move into Rust incrementally without destabilizing Android.

### Swift package and app layout

`macos/` uses a SwiftPM-first layout (`macos/Package.swift`) paired with a small
`.app` bundle script so contributors avoid `.xcodeproj` merge churn and run host
unit tests directly with `swift test`:

| Swift target      | Owns                                                                                     |
| ----------------- | ---------------------------------------------------------------------------------------- |
| `TntmuxFFI`       | Generated UniFFI Swift bindings, C module bridge, and linked `libtntmux_ffi.a`           |
| `TntmuxModel`     | Saved hosts, open-window records, preferences, `tntmux-config` codec, and Keychain store |
| `TntmuxWorkspace` | Session lifecycle, window coordinator, hover/focus sizing, power/occlusion, diagnostics  |
| `TntmuxRenderer`  | Demand-driven `CAMetalLayer`, Metal shaders, CoreText glyph atlas, and dirty-row uploads |
| `TntmuxApp`       | `NSApplicationDelegate`, standalone terminal windows, menus, and SwiftUI sheets/Settings |

Only `TntmuxApp` composes the other modules. `TntmuxModel` and `TntmuxWorkspace`
depend on no AppKit views so their state machines and persistence run in fast,
headless `swift test` suites.

## Terminal emulation and rendering

Each tmux window renders all of its panes and pane dividers on one
`CAMetalLayer`-backed `NSView` (`TntmuxTerminalView`), matching Android's
single-surface design ([rendering](../rendering.md)):

- **Event-driven scheduling.** No `CVDisplayLink` or `CADisplayLink` runs while
  idle. A render pass schedules only when a dirty snapshot arrives, user input
  changes selection or scroll offset, the window resizes, font size changes, or
  the focused pane's 15-second cursor-blink timer fires.
- **Instanced Metal pipeline.** Mirrors Android's three-lane GPU architecture:
  solid cell backgrounds, textured glyphs, and decorations (underlines,
  strikethrough, box-drawing, cursor, selection, and pane dividers). Each row
  occupies a stable slot in the instance buffer so unchanged rows stay untouched
  on the GPU and full-width scrolls rotate row mappings without re-uploading
  cell data.
- **CoreText glyph atlas.** Rasterizes glyphs on demand at the display's
  `backingScaleFactor` using `CTFont` and `CoreText`, preserving native macOS
  font fallback, bold/italic traits, CJK double-width cells, and color emoji
  (separate monochrome alpha and RGBA color atlas textures with LRU eviction).
- **Following-state geometry and output pacing.** When a passively following
  window's remote tmux grid differs from its `NSWindow` bounds, cells stay at
  the window's native font size (never scaled): smaller grids align top-left
  with dark background fill, and larger grids clip with scrollbars. The hovered
  or key window renders up to display refresh during interaction; unfocused
  visible windows apply a configurable 30 fps output cap (default on for macOS).

## Windowing, hover sizing, and input

### Standalone macOS windows

- Each open tmux window owns one standalone `NSWindow` with `tabbingMode =
  .disallowed` and `NSWindow.allowsAutomaticWindowTabbing = false`. Selecting a
  tmux window that already has an open macOS window brings that window forward
  instead of opening a duplicate.
- Closing a window (`Cmd+W`) durably removes it from the saved open-window list
  and releases its session lease. Closing the last window keeps TNTmux open in
  the Dock (`applicationShouldTerminateAfterLastWindowClosed` returns `false`)
  with zero open SSH leases, reachable through the menu bar and the
  **Connections / Sessions** manager window.
- Quitting (`Cmd+Q`) saves the open-window list, drains active leases under a
  bounded shutdown deadline, and leaves remote tmux sessions running. On the
  next deliberate launch, TNTmux restores saved windows clamped to active screen
  bounds, validates session identity before going live, and connects only
  visible windows.
- Resizing a macOS window recomputes `cols × rows` from content bounds and cell
  metrics (debounced 250 ms, clamped to 2–512 columns and 2–256 rows). `Cmd+`,
  `Cmd-`, and `Cmd0` change the window's font size and refit `cols × rows`.

### Hover and focus sizing

Each terminal view maintains a tracking area with `[.mouseEnteredAndExited,
.activeAlways, .inVisibleRect]`—never `.mouseMoved` in the background—and drives
a pure state machine in `TntmuxWorkspace`
([ADR 0010](../adr/0010-macos-hover-window-sizing.md)):

```text
Following ──(top-most hover + 200 ms)──▶ PinnedByHover
    ▲                                         │
    ├──(window becomes key)────────────▶ PinnedByFocus ◀──(becomes key)──┘
    │                                         │
    └────(leave / hide / sleep / close)───────┘
```

- **Hover claims size only, with occlusion checks.** Background hover triggers
  `resize-window` without activating TNTmux or stealing keyboard focus. On entry
  (and when an occluded window becomes exposed with the pointer already inside),
  TNTmux verifies `NSWindow.windowNumber(at: NSEvent.mouseLocation,
  belowWindowWithWindowNumber: 0) == window.windowNumber` and suppresses hover
  claims during active menus, modal sheets, or drags so covered background
  windows never steal size.
- **Hover-in debounce and passive ownership.** Pointer entry waits 200 ms
  (configurable) before pinning; exiting before the deadline cancels locally
  with zero tmux commands. While in `Following` or **Follow window size**, the
  window calls `SessionHandle::claim_window` without `resize-window` so pane
  edits, divider drags, and renames remain allowed
  ([window sizing](../control-mode.md#window-sizing)).
- **Yield without releasing.** Leaving hover, resigning key, minimizing,
  occlusion, display sleep, and screen lock yield back to `Following` and cancel
  any pending hover timer without sending `window-size latest`. If no other
  session resizes the window, tmux keeps its size and returning hover skips
  redundant `resize-window` commands; if another session resizes the window, the
  next hover or focus resizes tmux back to fit. Explicit **Follow window size**,
  system sleep, closing the window, and quitting release back to `window-size
  latest`.
- **Policy modes and overrides.** Settings offer **Hover and focus** (default),
  **Focus only**, and **Always pinned while visible**. Each window's View menu
  also provides **Fit to window** and **Follow window size** overrides.

### Native input, clipboard, and accessibility

- **Keyboard, multi-pane focus, and IME.** `TntmuxTerminalView` implements
  `NSTextInputClient` for dead keys, accented characters, CJK composition, and
  the macOS emoji picker. `Cmd` stays reserved for native macOS shortcuts;
  `Option` is configurable as macOS alternate characters or Meta
  (`ESC`-prefixed) per side. Clicking a pane focuses it locally (routing clicks
  to remote mouse tracking once focused), alongside pane-focus shortcuts and a
  subtle active-pane indicator. Tmux prefix chords run through a macOS command
  table that converges with Android as shared tables move into Rust.
- **Mouse and trackpad.** Smooth trackpad scrolling maps to local scrollback on
  the primary screen and to negotiated SGR/X10 mouse wheel events when the
  remote program requests mouse tracking; `.mouseMoved` enables only on a key
  window while `MouseTracking::Motion` is active. Dragging pane dividers sends
  `resize-pane`; dragging across cells selects text for `Cmd+C`, and `Cmd+V`
  sends chunked bracketed paste when enabled.
- **Remote clipboard (OSC 52).** Follows
  [ADR 0008](../adr/0008-accept-remote-clipboard-writes.md): `tntmux-vt` hooks
  `VTermSelectionCallbacks` (`set` capped at 256 Ki-characters, `query`
  returning `0`), suppresses writes during seed or snapshot replay, and emits a
  typed live event on the lease. Swift writes to `NSPasteboard` (with
  `org.nspasteboard.ConcealedType`) only for the focused pane of a visible
  key-focused window.
- **VoiceOver.** Implements `NSAccessibility` lazily, querying `tntmux-vt` for
  visible row text only when VoiceOver or another assistive client requests it,
  imposing zero cost during normal rendering.

## Transport, trust, and persistence

- **Transport and credentials.** Uses in-process `RusshTransport` over SSH exec
  channels ([ADR 0001](../adr/0001-use-tmux-control-mode-over-ssh.md)). The
  authentication chain tries `none` (Tailscale SSH), an SSH agent
  (`SSH_AUTH_SOCK` or an explicit `IdentityAgent` socket path so Finder-launched
  apps reach 1Password or Secretive), the host's Keychain key, the device
  Keychain key, and finally a Keychain password. Interactive password prompts
  run asynchronously in Swift UI before retrying connect, never blocking
  `CredentialSource` callbacks ([the FFI contract](../ffi.md#threading)).
  Secrets stay in the macOS Keychain scoped to the bundle's service name.
  Read-only `~/.ssh/config` parsing suggests host aliases, users, ports, and
  `IdentityAgent` paths.
- **Host-key verification and discovery.** Resolves the local Tailscale CLI
  across `/Applications/Tailscale.app/Contents/MacOS/Tailscale`, Homebrew paths,
  and `PATH` because Finder-launched apps inherit a minimal `launchd` `PATH`.
  `ChainVerifier` consults `TailnetVerifier` on port 22 when Tailscale is
  installed and running (returning `Unknown` when absent or stopped, while still
  failing closed on malformed output), then falls through to one
  `KnownHostsVerifier` over read-only `~/.ssh/known_hosts` and the app-owned
  writable TOFU pin store (`~/Library/Application Support/TNTmux/host_pins` or
  `TNTmux Dev/host_pins`, mode 0600, `isExcludedFromBackup = true`). Adding
  macOS TOFU updates
  [host keys and authentication](../security/host-keys-and-auth.md) and
  [the security model](../../ARCHITECTURE.md#security-model). `Mismatch` and
  `Revoked` stay terminal hard-fails: the UI identifies the failing trust source
  and directs users to Host Key Settings for app-owned pins or to
  `~/.ssh/known_hosts` (`ssh-keygen -R`) / tailnet management for external pins.
  Peer discovery uses local `TailscaleDiscovery` with optional Tailscale Devices
  API token fallback.
- **Cross-platform backup and restore.** Imports and exports Android's
  `tntmux-config` JSON (schema 1,
  [configuration export and import](../behavior/storage-and-hosts.md#configuration-export-and-import))
  while preserving Android's inner schemas (`hosts.schema == 1`,
  `workspace.schema == 3`, `preferences.schema == 1`), exact 7-field SHA-256
  `hostFingerprint`, and schema-1 enum values so Android always decodes macOS
  exports cleanly. The **Hover and focus** mode maps to `ADAPTIVE` (with macOS
  hover timings and unfocused output-cap defaults in additive optional fields
  ignored by Android's `ignoreUnknownKeys`), and `AuthFlavor` stays within
  `TAILSCALE_SSH`, `PASSWORD`, and `SSH_KEY`. Import enforces Android's safety
  rules: rejects `keyId == "device"`, remaps imported `PASSWORD` host IDs unless
  replacing the same host and flavor, supports **Merge with existing** and
  **Replace existing**, preserves or resets `autoSendCrashReports` accordingly,
  and excludes all secrets, pins, diagnostics, and crash reports.

## Performance and battery

All performance and battery rules in
[ARCHITECTURE.md](../../ARCHITECTURE.md#performance-and-battery) and
[visibility and battery](../behavior/visibility-and-battery.md) apply on macOS:

- **Zero idle wakeups.** No display links, background `.mouseMoved` tracking,
  polling loops, or idle timers run when terminals are idle or occluded.
- **Occlusion, display sleep, and system sleep.** When `NSWindow.occlusionState`
  reports a window invisible (minimized, fully covered, or on another Space),
  output pauses after the same 5-second grace as Android (`refresh-client -A
  %pane:pause`, and `no-output` with tmux 3.2a–3.6 safe pre-pause when all
  leases on a session go dormant). `NSWorkspace.screensDidSleepNotification` and
  `com.apple.screenIsLocked` cancel hover timers and yield active sizing without
  releasing remote window size; `NSWorkspace.willSleepNotification` releases
  pins and suspends every lease immediately, and `didWakeNotification`
  reconnects visible windows within a 2-second target.
- **Measurement.** Combine `tntmux-core`'s always-on energy counters with
  `os_signpost` frame intervals, headless Rust `tntmux-vt` throughput
  benchmarks, and macOS `powermetrics` / Instruments Energy Log profiles before
  landing hot-path changes.

## Diagnostics, signing, and distribution

- **Offline support and zero-SDK Sentry.** Mirrors Android's privacy boundaries:
  rate-limited operational warnings and salted breadcrumbs in bounded in-memory
  rings, an offline Tier 1 **Support** report (with opt-in Tier 2 setup details
  behind confirmation), and local Tier 1 crash capture persisted under
  non-backed-up app support storage (`isExcludedFromBackup = true`) with bounded
  count and byte limits. On launch, TNTmux scans
  `~/Library/Logs/DiagnosticReports/*.ips` for recent reports matching its
  bundle ID alongside sanitized Rust FFI panic summaries, strips user paths and
  hostnames, and stores only Tier 1 frames and metadata. When built with
  `TNTMUX_SENTRY_DSN`, a zero-SDK Swift `URLSession` client
  (`sentry_client=tntmux-macos/1.0`) uploads sanitized Tier 1
  envelopes—including Mach-O `debug_meta.images` (`type: "macho"`, `LC_UUID`
  `debug_id`, image load addresses) so Sentry Symbolicator resolves Swift and
  statically linked Rust frames—only on explicit click or opt-in to the shared
  `tntmux` Sentry project (`os=macOS`, `platform=cocoa`, release
  `com.tntmux.macos@<version>+<build>`). A companion script uploads `.dSYM`
  bundles with `--org tntmux --project tntmux` defaults.
- **Side-by-side bundles.** Release builds use bundle ID `com.tntmux`
  (**TNTmux**, indigo icon, `~/Library/Application Support/TNTmux`, Keychain
  service `com.tntmux`). Local development builds use `com.tntmux.dev` (**TNTmux
  Dev**, emerald icon, `~/Library/Application Support/TNTmux Dev`, Keychain
  service `com.tntmux.dev`) so release and development builds run side by side
  without sharing state.
- **Targets and signing.** Initial releases target Apple Silicon (`arm64`) on
  macOS 15 Sequoia and later, distributed directly outside the Mac App Store so
  `~/.ssh/*`, `SSH_AUTH_SOCK`, and the local Tailscale CLI work without sandbox
  restrictions. Early milestones use ad-hoc local signing; public releases ship
  as Developer ID signed and notarized `.dmg` and `.zip` archives on GitHub
  Releases alongside `THIRD_PARTY_NOTICES.txt`.

## Supply chain and CI

- **Licenses and zero extra Swift dependencies.** The macOS app links only Apple
  system frameworks (`AppKit`, `SwiftUI`, `Metal`, `CoreText`, `Security`,
  `Foundation`) plus TNTmux's Rust static library
  (`MIT`/`Apache-2.0`/`BSD`/`ISC` and the scoped UniFFI `MPL-2.0` exception). No
  GPL or AGPL code enters the app. If any external Swift package is ever added,
  `Package.resolved` pins its exact commit under the 3-day cooling-off and
  vetting rules in [dependencies](../practices/dependencies.md).
- **Path-filtered macOS CI.** `ci.yml` gains a path-filtered job on a pinned
  GitHub-hosted `macos-*` runner that runs only when `macos/`,
  `crates/tntmux-vt`, `crates/tntmux-ffi`, or shared Rust code changes. Adding
  this lane updates `scripts/ci/feedback.py` (adding a `macos` path category so
  `macos/` changes never fall into `unmapped` and trigger Android APK builds),
  `scripts/ci/public_feedback.py`, and `scripts/check-repo-policy.py` (allowing
  pinned `macos-*` runners alongside `ubuntu-24.04` and enforcing Swift
  formatting, wakeup-API guards such as `CVDisplayLink`/`CADisplayLink`, and
  lockfile checks).
