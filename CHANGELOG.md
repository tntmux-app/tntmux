# Changelog

All notable changes to TNTmux are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and
TNTmux follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.3.0] - 2026-12-27

### Added

- Non-secret **Backup & restore** under **Settings** to export and import hosts,
  preferences (including extra keys, macros, and hardware shortcuts), and the
  full open workspace tile layout (positions, sizes, z-order, grids, text sizes,
  labels, colors, camera, and focus) as JSON, with **Merge with existing** and
  **Replace existing** modes and a pre-apply summary. Passwords, SSH keys,
  Tailscale tokens, and host-key pins stay excluded by design.
- Side-by-side `com.tntmux.dev` (**TNTmux Dev**) package ID and emerald launcher
  icon for local debug, coverage, and minified builds, allowing local builds to
  install alongside the signed `com.tntmux` release.
- Automated Sentry native debug-symbol upload helper
  (`scripts/android/upload-sentry-symbols.py` and `draft-release.py
  --upload-sentry`) for DSN-configured releases.

### Changed

- Upgraded core and Android dependencies, including `russh` 0.67.1, `ssh-key`
  0.7.1, `tokio` 1.55.0, `uniffi` 0.33.0, and `androidx.activity` 1.13.1.

## [0.2.0] - 2026-12-25

### Added

- Freeform infinite GL desktop for remote tmux windows, with one-finger
  tap-and-drag zoom, sticky edge snapping (optional in **Settings** ›
  **Tiles**), edge-drag viewport auto-pan, and fullscreen mode with tile swipes.
- Rust control-mode core over in-process `russh` SSH exec channels, enforcing
  the tmux 3.2 version floor, restoring DECSCUSR cursor styles across capture
  seeds, and providing automatic reconnect, two-phase flow-control recovery
  (**Throttled** / **Resume**), configurable multi-client window sizing
  (**Adaptive**, **Always pinned**, **Focus only**, plus per-tile **Fit to
  tile** / **Follow window size**), and background foreground-service session
  leases.
- Trust-on-first-use SSH host-key verification and pinning, Keystore-backed
  Ed25519 device key and imported SSH keys, encrypted password storage, and
  optional Tailscale device discovery.
- Mobile terminal input with program-aware soft keyboard suggestions (shells,
  editors, pagers, and AI coding CLIs including Antigravity CLI), customizable
  extra-keys row (including **Paste**, **Unfocus**, custom macros, and an
  optional hideable edit button), hardware keyboard shortcuts, and tmux prefix
  chords.
- Disconnected-tile history inspection (**Hide** / **Show** / **Bottom**), text
  selection with edge-aware handles, hold magnifier, one-shot **Select text**
  for mouse-tracking programs, OSC 8 links, and OSC 52 clipboard copy.
- Offline-first **Support** diagnostics export with opt-in setup details, local
  crash report capture with pre-upgrade crash filtering, and opt-in zero-SDK
  Sentry crash reporting in DSN-configured builds.
- Signed release APK workflow with SHA-256 verification, native debug symbols
  archive, and `THIRD_PARTY_NOTICES`.
