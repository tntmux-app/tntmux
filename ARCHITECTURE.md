# TNTmux architecture

TNTmux is an Android and macOS (alpha) app for remote tmux sessions. Its Rust
core drives tmux's control mode over SSH exec channels. Android arranges windows
as tiles on one GL surface; macOS hosts each tmux window in a standalone Metal
window. The app owns presentation and connections; tmux owns sessions and panes.

```text
Android app and its foreground workspace service
  → feature modules and workspace controllers
  → Kotlin tmux adapters → UniFFI → Rust CoreClient
  → SSH exec channel with pipe stdio → remote tmux -C → tmux server

Pane output → control-mode parser → each lease's callbacks
  → termlib and libvterm → the GL desktop
```

The SSH server can be OpenSSH or Tailscale SSH. On the host, `tmux -C` talks to
its own server over the server's Unix socket
([ADR 0001](docs/adr/0001-use-tmux-control-mode-over-ssh.md)).

The rest of the docs:

| Content                 | Home                                                                                                                                                                                                                                                                                                                                                        |
| ----------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| What the app does       | [Behavior](docs/behavior/README.md) and the [user guide](docs/user-guide.md)                                                                                                                                                                                                                                                                                |
| Why it's built this way | [Decisions](docs/adr/README.md) and the [macOS design](docs/macos/design.md) ([plan](docs/macos/plan.md))                                                                                                                                                                                                                                                   |
| How a subsystem works   | [Testing](docs/testing.md), [the control-mode client](docs/control-mode.md), [the FFI contract](docs/ffi.md), [rendering](docs/rendering.md), [keyboard](docs/keyboard.md), [energy](docs/energy.md), [benchmarking](docs/benchmarking.md), [host keys and authentication](docs/security/host-keys-and-auth.md), [program plugins](docs/program-plugins.md) |
| Where a change goes     | [CONTRIBUTING.md](CONTRIBUTING.md)                                                                                                                                                                                                                                                                                                                          |
| Terms                   | [Glossary](docs/glossary.md)                                                                                                                                                                                                                                                                                                                                |

## Code map

### Rust

| Crate or module                                           | Owns                                                                                               |
| --------------------------------------------------------- | -------------------------------------------------------------------------------------------------- |
| [`tntmux-core`](crates/tntmux-core)                       | The core, with no UI and no FFI, in the modules below                                              |
| [`transport`](crates/tntmux-core/src/transport)           | The SSH transports, remote-command quoting, and stream lifetimes                                   |
| [`control`](crates/tntmux-core/src/control)               | Control-mode framing, command replies, layouts, input encoding, passthrough, and the session model |
| [`client`](crates/tntmux-core/src/client)                 | Connection pooling, session actors, output leases, lifecycle, and ordered event delivery           |
| [`ops.rs`](crates/tntmux-core/src/ops.rs)                 | One-shot tmux commands and their typed results                                                     |
| [`hostkey`](crates/tntmux-core/src/hostkey)               | Host-key verification                                                                              |
| [`discovery`](crates/tntmux-core/src/discovery)           | Desktop tailnet peer discovery (`desktop-tools`)                                                   |
| [`failure.rs`](crates/tntmux-core/src/failure.rs)         | Classes of remote failure                                                                          |
| [`keys.rs`](crates/tntmux-core/src/keys.rs)               | Generating the device key, and reading keys' public halves                                         |
| [`energy.rs`](crates/tntmux-core/src/energy.rs)           | Energy counters                                                                                    |
| [`diagnostics.rs`](crates/tntmux-core/src/diagnostics.rs) | Operational warnings for the app's log sink                                                        |
| [`tntmux-ffi`](crates/tntmux-ffi)                         | The UniFFI boundary, and the Tokio runtime behind it                                               |
| [`tntmux-vt`](crates/tntmux-vt)                           | Pinned `libvterm` C wrapper, damage tracking, scrollback, and snapshots (`desktop`)                |
| [`tntmux-testkit`](crates/tntmux-testkit)                 | In-memory SSH peers and control streams, for client tests                                          |
| [`tntmux-harness`](crates/tntmux-harness)                 | Real sshd and tmux versions in Docker, for transport tests                                         |

### Android

`:app` is the composition root, and `MainActivity` is the launcher.

| Gradle module       | Kotlin namespace                                                                        | Owns                                                                                                               |
| ------------------- | --------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------ |
| `:app`              | `com.tntmux`                                                                            | The Activity, navigation, lifecycle, and composition                                                               |
| `:app:smoke`        | `com.tntmux.app.smoke`                                                                  | The black-box smoke, which drives the minified app through its screen                                              |
| `:ffi`              | `com.tntmux.ffi`                                                                        | The generated FFI bindings and the native library                                                                  |
| `:core:input`       | `com.tntmux.core.input`                                                                 | The key catalog, shortcut and macro records, gestures, and pointer and paste modes                                 |
| `:core:model`       | `com.tntmux.core.model`                                                                 | Stored host and workspace records, geometry, validation, and codecs                                                |
| `:core:data`        | `com.tntmux.core.data`                                                                  | Persistence of the collection and the host catalog                                                                 |
| `:core:discovery`   | `com.tntmux.core.discovery`                                                             | Tailscale API discovery and device suggestions                                                                     |
| `:core:connections` | `com.tntmux.core.connections`                                                           | Connection, host-trust, and session contracts, and typed failures                                                  |
| `:core:tmux`        | `com.tntmux.core.tmux`                                                                  | Adapters over the generated bindings, and credentials                                                              |
| `:core:workspace`   | `com.tntmux.core.workspace`                                                             | Workspace coordination, the terminal controller, recovery, and sizing                                              |
| `:core:keyvault`    | `com.tntmux.core.keyvault`                                                              | SSH key storage and signing. Its availability checks and imports return typed results                              |
| `:core:secrets`     | `com.tntmux.core.secrets`                                                               | Encrypted tokens and passwords                                                                                     |
| `:core:ui`          | `com.tntmux.core.ui`                                                                    | Shared Compose surfaces, the window theme, the trust prompt's contract, title bar colors, and shortcut translation |
| `:core:testing`     | `com.tntmux.core.testing`                                                               | Fixtures shared by host tests                                                                                      |
| `:terminal:input`   | `com.tntmux.terminal.input`                                                             | The keyboard model, and the extra keys' libvterm codes                                                             |
| `:terminal:engine`  | `com.tntmux.terminal.engine`                                                            | The workspace's terminal engine, on termlib                                                                        |
| `:termlib`          | `org.connectbot.terminal`, with TNTmux's code in `com.tntmux.terminal.{api,gl,termlib}` | The emulator, the renderer, the IME adapter, and termlib's patches                                                 |
| `:diagnostics`      | `com.tntmux.diagnostics`                                                                | Energy sampling and reports, and support diagnostics                                                               |
| `:programs`         | `com.tntmux.programs`                                                                   | Program plugins, their registry, and replay recordings                                                             |
| `:feature:desktop`  | `com.tntmux.feature.desktop`                                                            | The desktop, tiles, and their gestures                                                                             |
| `:feature:hosts`    | `com.tntmux.feature.hosts`                                                              | The host editor, device suggestions, and device-key notices                                                        |
| `:feature:keys`     | `com.tntmux.feature.keys`                                                               | SSH key screens, the key picker, and key import state and notices                                                  |
| `:feature:sessions` | `com.tntmux.feature.sessions`                                                           | Session browsing and selection                                                                                     |
| `:feature:settings` | `com.tntmux.feature.settings`                                                           | Workspace preferences, key editors, Support, and About                                                             |
| `:feature:hostkeys` | `com.tntmux.feature.hostkeys`                                                           | Host pins and trust prompts                                                                                        |
| `build-logic`       | Included build                                                                          | Gradle conventions and the host and native builds                                                                  |

The modules form layers, from the top: `:app`, its smoke, and the test fixtures
in `:core:testing`; the features; `:terminal:engine` and `:diagnostics`; the
`:core` modules and `:terminal:input`; and `:programs`, `:termlib` and `:ffi`.
Shipped code depends only on its own layer or lower ones, on no test fixtures,
and on no other module of the top layer; nothing `:programs` reaches depends on
`:ffi`. `ModuleLayersPlugin` checks it.

Where to start:

| Area                                  | Start here                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| ------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Startup, composition, and the service | [`TntmuxApplication`](android/app/src/main/kotlin/com/tntmux/TntmuxApplication.kt), [`MainActivity`](android/app/src/main/kotlin/com/tntmux/MainActivity.kt), [`AppGraph`](android/app/src/main/kotlin/com/tntmux/AppGraph.kt), [`WorkspaceService`](android/app/src/main/kotlin/com/tntmux/WorkspaceService.kt)                                                                                                                                                                                                                                                                                                                                                                                                                               |
| Tiles and connections                 | [`CollectionCoordinator`, for durable changes, and `WorkspaceCoordinator`, for live leases](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace); most of its durable edits are plain functions in [`CollectionEdits`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/CollectionEdits.kt), and features reach it through [`WorkspaceCommands`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/WorkspaceCommands.kt)                                                                                                                                                                                                                                                                           |
| Attach, input, and recovery           | [`TerminalController`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/TerminalController.kt), which keeps its input, window sizing, pane edits, and recovery binding in [`TerminalInput`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/TerminalInput.kt), [`WindowSizing`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/WindowSizing.kt), [`PaneEdits`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/PaneEdits.kt), and [`TileRecovery`](android/core/workspace/src/main/kotlin/com/tntmux/core/workspace/TileRecovery.kt); and [the FFI adapters](android/core/tmux/src/main/kotlin/com/tntmux/core/tmux)                                                       |
| Desktop frames                        | [`DesktopView`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopView.kt) orders presentation, drawing, and input for each [`DesktopScene`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopScene.kt). [`DesktopPresentation`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopPresentation.kt) owns the visible tiles and fullscreen neighbors, [`DesktopRenderer`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopRenderer.kt) draws, and [`DesktopPaneReader`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopPaneReader.kt) identifies the rendered panes that take input or supply accessibility text. |
| Desktop interaction                   | [`DesktopStateHolder`](android/feature/desktop/src/main/kotlin/com/tntmux/feature/desktop/DesktopStateHolder.kt) holds state across frames. The [desktop module](android/feature/desktop/README.md) maps gestures, selection, editing, keyboard, and popup actions to their owners.                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| Renderer                              | [`com.tntmux.terminal.gl`](android/termlib/src/main/kotlin/com/tntmux/terminal/gl), and [the glue to termlib](android/termlib/src/main/kotlin/com/tntmux/terminal/termlib)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                     |
| Keyboard and program plugins          | [`:terminal:input`](android/terminal/input/src/main/kotlin/com/tntmux/terminal/input), and [the program registry](android/programs/src/main/kotlin/com/tntmux/programs/Programs.kt)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| Saved records                         | [`:core:model`](android/core/model/src/main/kotlin/com/tntmux/core/model) and [`:core:data`](android/core/data/src/main/kotlin/com/tntmux/core/data)                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           |

### macOS (alpha)

[`macos/`](macos/Package.swift) layers `TntmuxFFI`, `TntmuxModel`,
`TntmuxWorkspace`, `TntmuxRenderer`, and `TntmuxApp` over `tntmux-ffi` and
`tntmux-vt` ([macOS design](docs/macos/design.md)).

### Scripts

| Path                                 | Holds                                                                                                                                                     |
| ------------------------------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Root `build.gradle.kts`              | The isolated Kotlin formatter. The Android build starts in `android/`                                                                                     |
| `scripts/macos/`                     | Swift binding generation, `.app`/`.dmg` packaging, `.dSYM` Sentry upload, and macOS CI proofs                                                             |
| `scripts/dev/`                       | The developer loop: worktrees, focused tests, changed-line coverage, and the pre-push check                                                               |
| `scripts/ci/`                        | CI's change selection, job plans, and coverage and contribution checks                                                                                    |
| `scripts/check-repo-policy.py`       | The repository's policy check, with its helpers in `scripts/ci/`, such as `module_packages.py`, `package_cycles.py`, and `unsafe_policy.py`               |
| `scripts/harness/`                   | The Docker harness's image and pins                                                                                                                       |
| `scripts/android/`                   | Device tests, the emulator, and termlib's patch queue                                                                                                     |
| `scripts/jvm/`                       | The FFI's JVM proof, and binding generation                                                                                                               |
| `scripts/toolchain/`                 | Toolchain pins and installation                                                                                                                           |
| `.github/renovate.json`              | Update policy for the Cargo workspace, workflow pins, and shared Gradle catalog. A post-update command refreshes the Gradle builds and dependency records |
| `scripts/energy/`                    | Benchmarks and energy readouts                                                                                                                            |
| `patches/` and `third_party/crates/` | Ordered Git mail patches and the verified source snapshots Cargo builds ([dependency patches](docs/dependency-patches.md))                                |
| `third_party/termlib`                | termlib, a pinned submodule                                                                                                                               |

## Remote commands

TNTmux needs tmux 3.2 or later on the host for flow control and format
subscriptions; the core checks `tmux -V` once per pooled connection and refuses
older or unrecognized versions with `TmuxTooOld`. Every tmux command keeps these
invariants:

- **Quoting.** ssh and russh join a command's arguments into one string for the
  remote shell, so the transport shell-quotes every argument. A session name
  with a space, a quote, or a `$` never breaks a command or injects one. The
  transport suite tests this.
- **Finding tmux.** A non-interactive SSH command can get a minimal `PATH`.
  Every tmux command runs as `sh -c '…; exec tmux "$@"' tmux <args>`. The
  wrapper appends the usual install directories (Homebrew, MacPorts, pkgsrc,
  Linuxbrew, Nix, and `~/.local/bin`) to `PATH`, so a tmux already on it wins.
  Exit status 127 with the shell's not-found message is `TmuxMissing`.
- **Formats.** Everything the core parses comes from `-F '#{…}'` formats, never
  from tmux's human-readable output, which varies by version and locale.
- **A kill path.** Nothing waits on a remote process that it can't end. OpenSSH
  connections set `ServerAliveInterval` and `ServerAliveCountMax`, and russh has
  its own heartbeat ([Timeouts](#timeouts)).
- **Typed failures.** `failure.rs` classifies a failed command: an unreachable
  host, failed authentication, a check-mode sign-in (with its URL), no tmux
  server, a missing session, missing tmux, tmux below 3.2, or another remote
  exit. The core keeps the exit status and stderr for diagnostics.

## Transport

The transports are async, and each host's connection handle takes `&self`, so
the core can probe many hosts at once.
[`transport`](crates/tntmux-core/src/transport/mod.rs) defines the ports:
one-shot exec, streamed exec, and optional liveness managed per session.

- **`RusshTransport`** is the app's transport, in process, behind the Cargo
  feature `transport-russh`. It opens exec and stream channels over one SSH
  session per connection. Its auth chain tries none, the agent, the host's
  imported key, the device key, and then the password; the core asks the app for
  each credential only when the chain reaches it. Host keys go through the
  core's verifiers.
  [Host keys and authentication](docs/security/host-keys-and-auth.md) defines
  both. In [`russh`](crates/tntmux-core/src/transport/russh), `handshake` bounds
  the initial exchange and counts socket traffic. `handler` verifies host keys
  and reports sign-in prompts. `auth` runs the credential chain and signs with
  the chosen key. `heartbeat` probes while the connection has active demand, and
  `channel` pumps exec streams.
- **`OpenSshTransport`** runs the system `ssh` with a ControlMaster per host,
  and leaves host keys and credentials to the user's SSH configuration. The host
  transport tests use it with the `desktop-tools` Cargo feature.
- **Adapters.** `ExecStream::new` takes owned async I/O and an exit future. The
  future owns whatever cancellation a dropped stream or wait needs.
  `TransportError::Backend` keeps the backend's typed error as its source.
- **Discovery.** Android uses saved hosts, MagicDNS names, and optional
  suggestions from Tailscale's API through `:core:discovery`
  ([behavior](docs/behavior/storage-and-hosts.md#tailscale-and-notifications)).
  Desktop callers can query `TailscaleDiscovery` directly with `desktop-tools`.
  `TailnetVerifier` also uses that feature. The Android FFI build enables
  `transport-russh` on the core.

### Timeouts

All bounds live in `crates/tntmux-core/src/transport/russh/`, `client/`, and
`crates/tntmux-ffi/src/core.rs`:

- **Liveness:** active russh connections send keepalive probes after idle
  silence and close stalled streams; dormant connections send no keepalives and
  probe only when demand resumes.
- **Handshake and auth:** key exchange, authentication, local agent waits, and
  Tailscale check-mode sign-ins each have bounded silence deadlines; TCP connect
  uses no app-side timeout so MagicDNS IPv6-to-IPv4 fallback completes.
- **Sessions and lifecycle:** overdue command replies end the session for
  reattach, and suspend/shutdown bound actor drain and runtime teardown.

A reconnect makes a new connection. It never revives the old one.

## Control-mode client

The core speaks tmux's control-mode text protocol. On the host, `tmux -C`
handles the binary protocol with its own server. In the core's
[control model](crates/tntmux-core/src/control/model/mod.rs), `SessionClient`
owns the command queue and session state. It routes correlated replies and
notifications to their handlers. Seeding, pane and window edits, input, output
flow control, and subscriptions each have their own module.
[The control-mode client](docs/control-mode.md) gives the protocol's rules, and
how the app sizes each tile's window.

## FFI contract

The [FFI crate](crates/tntmux-ffi/src) exports its Rust API at the crate root.
`core` and `session` expose the two entry objects. `runtime` owns their Tokio
runtime. `events`, `diagnostics`, and `raw_output` deliver callbacks. `records`
translates hosts, sessions, snapshots, and energy counters. `keys` imports and
generates keys, `credentials` adapts saved credentials, and `errors` translates
failures.

`:ffi` generates the Kotlin bindings at build time
([ADR 0002](docs/adr/0002-use-a-typed-uniffi-boundary.md)).
[The FFI contract](docs/ffi.md) gives the boundary's rules: ownership, leases,
event order, threading, errors, and raw output.

## Android app

- **Two kinds of screen.** The desktop, its tiles, and fullscreen are Views
  drawn on one GL surface. The other screens are Compose. A desktop popup may
  use Compose while it's open, but the desktop's frames never run Compose
  ([ADR 0004](docs/adr/0004-render-the-desktop-on-one-gl-surface.md)).
- **UI text.** Each UI module owns its string and plural resources. Shared key
  labels and session counts live in `:core:ui`. Compose and the desktop Views
  resolve text for the current configuration.
- **Composition.** Only `:app` composes features, and Gradle refuses a
  dependency on a feature from any other module. `:app` routes full-screen menu
  and management screens on one sealed Navigation 3 `AppRoute` back stack with
  shared top-bar chrome, and provides the desktop's extra-keys editor, trust
  prompts, and key picker through typed slots.
- **The workspace outlives Activities.** The coordinator and the foreground
  service own every connection, and reconnect only for visible demand
  ([ADR 0005](docs/adr/0005-keep-the-workspace-alive.md)).
- **Tiles.** Each tile binds one window in a checked session. It keeps a stable
  ID, its focus, and its grid. tmux stays the authority on sessions and pane
  geometry.
- **Storage.** DataStore serializes edits. A corrupt file fails visibly, and
  stays as it was. The workspace stores the desktop camera, tiles, and whether
  service restoration may reconnect after Exit. App preferences have their own
  file, which Settings and the desktop reach through `SettingsRepository`. Its
  writes pass the workspace's command gate. Each tile refers to a catalog host
  by ID and records a fingerprint of the connection settings the user selected.
  Changing those settings requires a new session selection. Golden fixtures
  cover the host catalog, workspace, preferences, and migration from the layout
  that included preferences.
- **Module gates.** Repository policy checks each module's namespace and source
  packages against its path, and package cycles against their allowances
  ([the checks](docs/ci.md#the-checks)). Gradle checks the bindings' consumers
  and each module's declared dependencies
  ([feedback](docs/ci.md#feedback-ciyml)).
- **termlib.** The [vendoring record](third_party/termlib.metadata.json) names
  termlib's pinned gitlink and the bundled libvterm revision. One
  [series](android/termlib/patches/series) orders the root-relative Git mail
  patches for Kotlin and native sources. Gradle, host and Android CMake, and the
  package checker prepare their source trees with the same importer. Limit each
  patch to a hook, a minimal fix, or a minimal performance change. Keep new app
  logic in TNTmux's own packages. Reserve native patches for changes that need C
  or C++. See the [refresh procedure](docs/termlib.md#upgrading-termlib).

## Rendering pipeline and threads

Pane output goes from tmux's control stream, through the core's raw output
callback and the tile's `TerminalController`, into the pane's emulator. The GL
thread draws termlib's snapshots of each terminal on one surface, and redraws
only what changed. [Rendering](docs/rendering.md) gives the pipeline, and a
table of the [threads](docs/rendering.md#threads).

## Extension points

[CONTRIBUTING.md](CONTRIBUTING.md#where-to-make-a-change) lists where each
common change goes, and the test that proves it.

## Performance and battery

No change may cause a statistically significant loss of performance or battery
life ([ADR 0007](docs/adr/0007-preserve-performance.md)).

What this protects:

- **Foreground cost and smoothness:** cycles per second (the battery proxy), app
  and system CPU, GPU time, frame rate, and frame times, as the
  [benchmark suite](docs/benchmarking.md#the-benchmark-suite) measures them.
- **Background cost:** the
  [visibility and battery rules](docs/behavior/visibility-and-battery.md). No
  new alarms, wakelocks, jobs, timers, or polling, no idle frame ticker, and no
  work for hidden tiles or dormant clients.
- **Responsiveness:** returns and recoveries within the lifecycle proofs'
  2-second bar.
- **Memory:** bounded buffers, and memory that stays steady through a soak.

The hot paths, where work scales with output, input, or time:

- **Output:** the core's read of tmux's stdout, the frame parser, the output
  gate, the raw output callback, termlib and libvterm, snapshots, and the
  renderer.
- **Frames:** scene planning, damage, atlas packing, instance building, and the
  GL calls.
- **Gestures:** each pointer move, through the camera, hit-testing, and frame
  rate classes.
- **Input:** each key, through the keyboard model, commands, and bindings, to
  `send-keys`.
- **Titles and programs:** title subscriptions and passive program detection.
- **The background:** the service, connections, keepalives, and the core's
  timers. There the cost is wakeups, not cycles.

Main is measured every few days, not on every PR, against the last main
measured, with the [benchmark suite](docs/benchmarking.md), the
[phone proofs](docs/device-and-phone-tests.md#phone-proofs), and the
[energy readout](docs/energy.md). A loss is a change in the costly direction
whose 95% confidence interval excludes zero, and it gets traced and fixed.

If a change can't keep performance while it keeps this file's invariants and the
practices in [docs/practices/](docs/practices/code.md), explain why in the code
and in the PR, and get a maintainer's approval before you merge it.

## Security model

- **No inbound listeners.** The app opens no inbound listeners. It makes
  outbound SSH connections to your configured hosts, plus optional outbound
  HTTPS requests to Tailscale's Devices API (only if you enter a token) and to a
  build-configured Sentry endpoint (only when you tap **Send crash report** or
  opt in to automatic crash uploads). An SSH exec channel carries no authority
  beyond its connection, and there's no local forwarded socket to protect.
- **The SSH server authorizes.** Tailscale SSH uses tailnet identity and SSH
  ACLs; OpenSSH, reached directly or over Tailscale, uses its own
  authentication. Tailscale SSH needs no ACL beyond ordinary `ssh` rules, since
  nothing is forwarded and no pty is requested. A Tailscale check-mode sign-in
  holds the login open while the user signs in from a link the app shows. A
  tailnet that records SSH sessions records exec channels as control-mode text.
- **Secrets.** Passwords and keys stay in the Android Keystore, or are encrypted
  with a Keystore key. Backups and device transfers leave them out. A password
  crosses the FFI only when a sign-in reaches it, and Rust never stores it. Only
  public halves of keys are ever shown.
- **Host keys.** Android verifies against its app-owned `known_hosts` files and
  prompts on first contact. macOS chains optional `TailnetVerifier` pins ahead
  of one `KnownHostsVerifier` spanning read-only `~/.ssh/known_hosts` and the
  app's backup-excluded `host_pins`. It attributes mismatches and revocations to
  their trust source and prompts only on `Unknown`.
- **Quoting** is a security boundary ([Remote commands](#remote-commands)).

[Host keys and authentication](docs/security/host-keys-and-auth.md) has the
details. [Dependencies](docs/practices/dependencies.md) covers the defense of
the supply chain.

## Diagnostics

- **Rate-limited operational warnings:** Rust core warnings, sanitized FFI panic
  summaries, and renderer/termlib warnings (from an allowlist of termlib
  loggers) emit fixed labels and typed categories—never reply bodies or SSH
  stderr—to logcat and bounded in-memory buffers alongside a fixed primitive
  ring of state-transition breadcrumbs with per-process salted host and tile
  IDs.
- **Offline-first bug reports:** in **Settings → Support**, you can copy or
  share a PII-free Tier 1 report (attaching a transient cache file via
  `FileProvider` when large). An off-by-default switch behind a confirmation
  dialog appends export-time Tier 2 setup details (host aliases/ports,
  session/window names, active programs, default keyboard package); setup
  details are never persisted to preferences or backups, and secrets, terminal
  text, clipboard, keystrokes, and SSH stderr never enter any report.
- **Local crash capture and opt-in Sentry:** uncaught JVM exceptions and API 30+
  `ApplicationExitInfo` crashes, ANRs, and sanitized tombstones persist under
  `noBackupFilesDir/crashes/` with bounded count and byte limits, prompt on next
  launch for post-upgrade crashes, and list in **Support**. When built with
  `TNTMUX_SENTRY_DSN`, a zero-SDK client sends sanitized Tier 1 crash reports
  only on manual tap or opt-in.

## Testing

[Testing](docs/testing.md) describes the test tiers, where each kind of test
lives, and how to run it. Local `tmux -C` over pipes has the exec channel's
shape, byte for byte, so most control-client tests need no network, and the
Docker harness tests the transports against real sshd and tmux versions.
`scripts/smoke-exec.py -c <host>` checks a real host end to end before each
release, and after any change to transport behavior.

## Reuse inventory

| Need                             | Choice                                                                                                   | License            |
| -------------------------------- | -------------------------------------------------------------------------------------------------------- | ------------------ |
| Host test transport              | System OpenSSH (exec channels, ControlMaster)                                                            | BSD                |
| In-process SSH                   | russh                                                                                                    | Apache-2.0         |
| tmux server and control endpoint | System tmux, on the host                                                                                 | ISC                |
| Control-mode client              | TNTmux's own, from tmux's control-mode docs, with iTerm2 as a behavioral reference (GPL; no code copied) | MIT                |
| Terminal emulator and view       | connectbot/termlib, on libvterm                                                                          | Apache-2.0 and MIT |
| Android–Rust FFI                 | UniFFI ([its license exception](docs/practices/dependencies.md#licenses))                                | MPL-2.0            |
| Android tailnet discovery        | Tailscale Devices API                                                                                    | —                  |
| Desktop tailnet discovery        | System Tailscale CLI (`desktop-tools`)                                                                   | BSD                |
