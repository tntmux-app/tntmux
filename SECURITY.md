# Security policy

## Reporting a vulnerability

Report suspected security vulnerabilities privately through
[GitHub private vulnerability reporting](https://github.com/tntmux-app/tntmux/security/advisories/new).
Don't open a public issue, pull request, or discussion for a security report.

Include as much of the following as you can without sharing private keys,
passwords, or production host names:

- The affected TNTmux version, Android version, and tmux version.
- Steps to reproduce or a minimal proof of concept.
- The impact and any suggested mitigation.

## Supported versions

| Version | Supported |
| ------- | --------- |
| `0.2.x` | Yes       |
| `< 0.2` | No        |

## Scope

In scope:

- SSH host-key verification, pinning, mismatch handling, and revocation.
- Authentication flows, Android Keystore key storage, and encrypted credential
  handling.
- Remote tmux command quoting and control-mode framing boundaries.
- Release APK integrity, signing verification, and supply chain build controls.
- Redaction of secrets, host names, terminal output, and keystrokes in
  diagnostics, local crash reports, and opt-in Sentry crash uploads, plus
  build-time Sentry DSN validation.

Out of scope:

- Vulnerabilities in remote SSH servers, tmux itself, Tailscale, or third-party
  terminal programs running inside tmux.
- Attacks that require a rooted or already compromised Android-powered device.

## Security architecture summary

TNTmux opens no inbound listeners. It makes outbound SSH connections to your
configured hosts, optional outbound HTTPS requests to Tailscale's Devices API
only when you enter an API token, and optional outbound HTTPS crash uploads only
in builds configured with a build-time Sentry DSN when you tap **Send crash
report** or enable the off-by-default automatic upload switch.
[Host keys and authentication](docs/security/host-keys-and-auth.md) specifies
the full security boundary:

- **Host-key verification:** Android enforces trust on first use against an
  app-private `known_hosts` pin store excluded from backups and device
  transfers. Key mismatches and revoked keys fail closed with no connect
  override; resetting a pin requires deliberate confirmation in **Host key
  settings**.
- **Credentials and keys:** saved passwords, Tailscale API tokens, and SSH keys
  stay in Android Keystore hardware where supported or encrypted with a Keystore
  AES key, excluded from backups. Passwords cross FFI only when authentication
  reaches the password step and are never stored by Rust.
- **Command quoting:** every remote tmux argument is shell-quoted before passing
  to SSH exec channels.
- **Release verification:** verify downloaded APKs against the release SHA-256
  and signing certificate fingerprint documented in
  [Releasing the Android app](docs/releasing.md#the-release-key).
