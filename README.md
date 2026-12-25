<picture>
  <source
    media="(prefers-color-scheme: dark)"
    srcset="docs/brand/tntmux-logo-dark.svg"
  >
  <img src="docs/brand/tntmux-logo.svg" alt="TNTmux" height="72">
</picture>

TNTmux ("Tiles 'n' Terminals") is an Android client for remote tmux sessions
over SSH. Its Rust core drives tmux's control mode (`tmux -C`), and its Kotlin
app draws each session's windows as freeform tiles on one infinite GL desktop.

<img src="docs/images/desktop-tiles.png" alt="TNTmux desktop showing two live tmux windows from one session on an infinite canvas" width="360">

<!-- vale Google.FirstPerson = NO -->
<!-- Personal maintainer introduction intentionally uses first-person voice. -->

> **Why did I make this?** I have a small home lab and wanted to have a way to
> manage my servers without having to sit in front of my computer all the time.
> Termux works fine for the occasional SSH, but it quickly drains your battery,
> especially in the background, doesn't reconnect automatically, and doesn't
> support swipe typing. So I created TNTmux to solve all of these. TNTmux uses
> almost no battery when backgrounded, reconnects automatically, draws the
> screen efficiently, supports swipe typing and voice dictation, copy/paste,
> clickable links, and a lot more. It supports Tailscale SSH with easy one-click
> auth and tailnet discovery. It's great for AI CLIs, system administration, TUI
> dashboards, etc.

<!-- vale Google.FirstPerson = YES -->

## Status

TNTmux is `0.x` software in active daily use.

What works today:

- **Freeform tiled desktop and fullscreen:** arrange tmux windows across one
  infinite desktop with one-finger tap-and-drag zoom, edge snapping, and
  edge-drag auto-pan, or expand the focused tile to fullscreen with swipe
  navigation between tiles.
- **Native tmux panes and sizing:** render tmux's pane layout with shared glyph
  geometry, resize tiles in whole cells or scaled text, choose how tiles pin
  tmux window sizes across clients, match another tmux client's size, and resize
  or swap panes directly.
- **Mobile-first terminal input:** optional keyboard suggestions with
  program-aware plugins (shells, editors, pagers, and AI coding CLIs), a
  customizable extra-keys row with macros and actions, hardware keyboard
  shortcuts, and tmux prefix chords.
- **Persistent SSH workspace:** background foreground-service connections over
  in-process `russh`, trust-on-first-use host key pinning, Keystore-backed
  Ed25519 device key and imported SSH keys, automatic reconnect, and
  disconnected-tile scrollback inspection.
- **Offline-first support reports:** on-device diagnostic and crash reports that
  stay local unless you explicitly copy, share, or opt in to sending them.

See open
[known limitations](https://github.com/tntmux-app/tntmux/issues?q=is%3Aissue+is%3Aopen+label%3A%22known+limitation%22)
for tracked gaps and edge cases.

## Install

Download signed APKs from
[GitHub Releases](https://github.com/tntmux-app/tntmux/releases). GitHub
Releases is the only official distribution channel until F-Droid and Google Play
listings are added.

Verify every downloaded APK before installing:

1. Compare the file's SHA-256 checksum (`sha256sum tntmux-X.Y.Z.apk`) with the
   SHA-256 published in the release notes.
2. Check the signing certificate with `apksigner verify --print-certs
   tntmux-X.Y.Z.apk` and confirm its `certificate SHA-256 digest` matches the
   release key fingerprint (the same hex without colons):

```text
B6:35:6D:E1:49:A4:6E:C9:1C:D7:06:A8:AB:0E:C5:6F:A5:C3:78:07:8B:52:30:71:5E:0D:FE:72:D6:C2:93:A8
```

See [Releasing and installing](docs/releasing.md#installing) for upgrade notes
and switching between development and release builds.

## Quick start

### Requirements

- **Android:** Android 8.0 (API 26) or later.
- **SSH host:** any OpenSSH server, or Tailscale SSH. Tailscale is optional.
- **tmux:** tmux 3.2 or later on each host. Tested against tmux 3.2a, 3.3a, 3.4,
  3.5a, 3.6, and 3.8 on Linux servers. Designed for macOS servers (including
  Homebrew's tmux), though macOS hosts are currently untested.

### Connect your first tile

1. Touch & hold the empty desktop to open the **Workspace** drawer, then tap
   **Connections** and **Add host**.
2. Enter the host name, SSH address (or MagicDNS name), port, username, and
   sign-in method (**Tailscale SSH (none)**, **Password (device key tried
   first)**, or **SSH key**), then tap **Save**.
3. Tap the host card to connect. On first contact, verify the host's `SHA256:`
   fingerprint out of band (for example, `ssh-keygen -lf
   /etc/ssh/ssh_host_ed25519_key.pub`) and tap **Pin & connect**.
4. Tap an existing tmux session or window, or tap **+ New session…** to create
   one and open it as a tile.
5. For password hosts, open the host editor and tap **Copy key-install command**
   to add TNTmux's Keystore-backed Ed25519 device key to
   `~/.ssh/authorized_keys` so future logins don't need the password.

See the [user guide](docs/user-guide.md) for gestures, keyboard setup, program
plugins, and settings.

## Privacy

TNTmux collects no telemetry, analytics, or usage data and sends no crash
reports by default. The app connects only to the SSH hosts you configure, and to
Tailscale's Devices API only if you enter a Tailscale API token for optional
host discovery. Diagnostic exports and local crash reports stay on your device
unless you explicitly copy, share, or tap **Send crash report** (or turn on the
off-by-default **Automatically send crash reports** switch under **Settings ›
Support** in builds configured with a crash-reporting endpoint). Uploaded crash
reports contain only sanitized crash and diagnostic data, never setup details,
hostnames, SSH keys, tokens, or terminal text.

## How TNTmux is built

TNTmux's code is written mostly by AI coding agents under the owner's direction.
The owner sets the product decisions, architecture, security boundaries, and
quality rules, and uses the app daily. Every change undergoes independent human
and/or agent review, repository policy and supply chain checks, and changed-line
coverage gates; device tests run nightly.

<!-- vale Google.FirstPerson = NO -->
<!-- Personal maintainer background intentionally uses first-person voice. -->

> **Who am I?** I'm Tim Norman, a software engineer with 35 years of experience
> at startups, FAANG companies, plus my own small company.

<!-- vale Google.FirstPerson = YES -->

## Build from source

On Linux x86-64 (with `ca-certificates`, `curl`, `unzip`, `tar`, `xz-utils`,
`python3`, `git`, and a C toolchain installed; add `openssh-client` to run the
Rust host-key tests):

```sh
git clone --recursive https://github.com/tntmux-app/tntmux.git && cd tntmux
env=$(scripts/toolchain/install.py --env jdk rust cargo-ndk sdk) && eval "$env"
android/gradlew -p android :app:assembleDebug
```

Run `cargo test --locked -p tntmux-core --features desktop-tools` to exercise
the Rust logic tests. Running the `termlib` patch-queue tests requires Git 2.44
or later (Ubuntu 24.04 ships Git 2.43). For macOS and Android Studio setup, see
[Toolchain and dependency pins](docs/toolchain-pins.md#building).

## Documentation and project links

- [User guide](docs/user-guide.md) and
  [behavior specifications](docs/behavior/README.md)
- [Architecture](ARCHITECTURE.md) and [decisions](docs/adr/README.md)
- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md) and
  [host keys and authentication](docs/security/host-keys-and-auth.md)
- [Code of conduct](CODE_OF_CONDUCT.md)
- [Changelog](CHANGELOG.md)
- [MIT License](LICENSE) and [third-party notices](THIRD_PARTY_NOTICES)

## Trademarks

Optional Tailscale support: lists your tailnet's machines with an API token. Not
affiliated with or endorsed by Tailscale Inc. Tailscale is a registered
trademark of Tailscale Inc.

TNTmux is an independent client for tmux and isn't affiliated with the tmux
project.
