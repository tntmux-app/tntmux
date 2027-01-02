# Host keys and authentication

TNTmux checks each SSH server's host key before it signs in, and then tries a
fixed chain of sign-in methods. The rules below are the app's security boundary.
Change one only as a design change, and update the
[security model](../../ARCHITECTURE.md#security-model) in the same PR. Host and
session behavior is in
[Saved workspace, hosts, and distribution](../behavior/storage-and-hosts.md).

Tailscale is optional: an ordinary SSH host doesn't need it. Automatic reconnect
stops at any trust or sign-in failure that needs the user, and never skips a
prompt or a pin. Exit disconnects all, cancels the retries, and leaves the
remote tmux sessions running. The core's `hostkey` module holds the verifiers.
Their trait is synchronous, so `RusshTransport` calls them from russh's
`check_server_key` through `spawn_blocking`.

## Rules for every policy

- **`Mismatch` and `Revoked` are terminal.** No UI offers to continue anyway. To
  recover, the user resets the pin out of band and then makes a fresh first
  contact ([Mismatch and pin reset](#mismatch-and-pin-reset)).
- **Only the Android and macOS apps prompt for `Unknown` under trust on first
  use.** Non-interactive callers (such as tests and command-line harnesses)
  surface `Unknown` as a typed error that tells the user how to pin the key: ssh
  to the host once, or check its tailnet membership.
- **Verifier errors fail closed.** When an active trust source can't be read (an
  unreadable `known_hosts`, or malformed status JSON from a running `tailscale`
  daemon), the connection stops: such an error is never `Unknown`, and never
  trusted. On macOS, where Tailscale is optional, an absent `tailscale` binary
  or a stopped Tailscale daemon falls through to `known_hosts` as `Unknown`.
- Two keys are equal when their algorithms and key blobs are; comments and
  formatting never matter. A fingerprint shown to the user takes OpenSSH's form,
  `SHA256:<unpadded base64>`, exactly as `ssh-keygen -lf` prints it.

## Desktop: tailnet hosts

`TailnetVerifier` pins against each peer's `sshHostKeys` in `tailscale status
--json`, which are full `<alg> <base64>` lines. tailscaled learns these keys
over Tailscale's authenticated control plane, so a match binds the SSH server to
the WireGuard identity that the connection already routes to. The distributed
pins exist before the first contact. Desktop callers enable `desktop-tools` and
use `ChainVerifier` to try `TailnetVerifier` before `KnownHostsVerifier`.
`Unknown` is the only verdict that falls through. On macOS,
`TailnetVerifier::optional_desktop` resolves `Tailscale.app`, Homebrew, and
`PATH` binaries and returns `Unknown` when Tailscale isn't installed or isn't
running, while still failing closed on malformed status output from a running
daemon.

- A peer matches what a user can type: its tailnet short name (`HostName`), its
  MagicDNS name (`DNSName`, ignoring case and a trailing dot), or a Tailscale
  IP. The `Self` node never matches.
- **Port 22 only.** Tailscale SSH answers on port 22 of the tailnet address. The
  control plane doesn't vouch for an sshd on any other port, so
  `TailnetVerifier` returns `Unknown` there, and the
  [`known_hosts` rules](#desktop-other-hosts) decide.
- A peer with no `sshHostKeys`, which doesn't run Tailscale SSH, is `Unknown`,
  never trusted by default, and the `known_hosts` rules decide.
- A distributed key with the presented key's algorithm and a different blob is a
  `Mismatch`, which is terminal.

## Desktop: other hosts

`KnownHostsVerifier` applies OpenSSH's `known_hosts` rules to the user's own
files passed by the caller. The live desktop tests pass `~/.ssh/known_hosts`.

- The candidate name is the host, lowercased and without a trailing dot, for
  port 22, and `[host]:port` for any other port, exactly as OpenSSH writes it.
- Patterns take `*` and `?` globs and `!` negation. A matching negation vetoes
  the whole entry. Hashed `|1|salt|hash` entries compare by HMAC-SHA-1, and
  tests check them against `ssh-keygen -H` output.
- `@revoked` with a matching key is `Revoked`, in any order: revocation wins
  over every other matching entry in every file. It revokes that key, not the
  host's other keys.
- The verifiers ignore `@cert-authority` entries, which are never trusted and
  never a mismatch, so a host with only CA entries is `Unknown`. The russh
  transport never offers host-certificate algorithms, so a server is checked by
  its plain host key, and a certificate that arrives anyway fails closed.
- Malformed lines are skipped: never fatal, and never trusted. A missing file
  means no pins (`Unknown`). An existing file that can't be read is a verifier
  error, which fails closed.
- A different key with the same algorithm is a `Mismatch`. A host known only
  under other algorithms is `Unknown`, and `FirstContact.known_other_algorithms`
  lists those algorithms for the [prompt's warning](#first-contact-prompt).

The OpenSSH transport, which the core's desktop tests use, never calls these
verifiers: the `ssh` binary checks `known_hosts` itself. TNTmux sets
`BatchMode=yes` and leaves `StrictHostKeyChecking` alone, so an unknown host
fails closed ("Host key verification failed") instead of prompting. An
interactive ssh to the host fixes that.

## Android and macOS: trust on first use

Android has no `tailscale` command, so every host uses trust on first use with
the app's private pin store (`filesDir/host_pins`). macOS tries
`TailnetVerifier` first when Tailscale is running, and falls through to one
unified `KnownHostsVerifier` spanning read-only `~/.ssh/known_hosts` and the
app's writable `host_pins` (excluded from Time Machine and iCloud backups). That
single verifier guarantees `@revoked` entries in `~/.ssh/known_hosts` override
any app pin and attributes each `Mismatch` or `Revoked` error to its trust
source (`Tailnet`, `KnownHosts`, or `AppPinStore`) so the UI never mutates
`~/.ssh/known_hosts`. Neither Kotlin nor Swift matches host keys itself.

### Pin store

- The store is one `known_hosts` file (`filesDir/host_pins` on Android, or
  `Application Support/TNTmux/host_pins` on macOS), and the
  [`known_hosts` rules](#desktop-other-hosts) apply to it unchanged. Backups and
  device transfers leave it out: pins are trust decisions, not data to restore
  silently onto a new device. They leave out the secrets store and the SSH keys'
  file too, since the Keystore or Keychain keys that open them stay on the
  device.
- Entries are written unhashed: `[host]:port` or the bare host, the full key,
  and the pin date (`YYYY-MM-DD`) as the comment, so the
  [pin reset](#mismatch-and-pin-reset) can list them. Hashing would hide host
  names only from an attacker who can already read the app's storage.
- The store holds one entry per host, port, and algorithm. Pinning a new
  algorithm for a known host appends an entry, and never replaces a pin.

### First-contact prompt

Only `Unknown` opens the prompt. It shows the host, port, key algorithm, and
`SHA256:` fingerprint, verbatim from `FirstContact`. It asks the user to check
the fingerprint out of band, for example with `ssh-keygen -lf
/etc/ssh/ssh_host_<type>_key.pub` on the host, or in another session that's
already trusted. It has only two actions: **Pin & connect** appends the pin and
connects, and **Cancel** stops and writes nothing.

`FirstContact` also carries the key's canonical OpenSSH fields, which the prompt
doesn't show. On **Pin & connect**, the core's `HostPinStore` parses that key
again, and writes only if its algorithm and fingerprint match the prompt's. The
app names the store in `CoreConfig.host_pins_file` (or
`DesktopCoreConfig.host_pins_file` on macOS), apart from any read-only
`known_hosts` files, and never builds a `known_hosts` line itself. Writes are
serialized, bounded in size, mode 0600, and atomic, and they keep unrelated
lines. The app then connects again from scratch, so a key that changed after the
prompt is a mismatch.

When `known_other_algorithms` isn't empty, the prompt is the warning variant:
"This host is already pinned with <algorithms>, but is now presenting a
<algorithm> key." It looks visibly different, since an attacker would use this
key-type downgrade. It has the same two actions.

### Mismatch and pin reset

- `Mismatch` and `Revoked` never reach a prompt. Instead, a hard-fail screen
  shows the host, the key type, and the presented fingerprint. For a mismatch,
  it adds the pinned fingerprints and warns that a changed key can mean
  interception. For a revoked key, it says that the key is explicitly revoked.
  It has no connect button: its only actions are **Host key settings** and, on
  the full screen rather than a tile, **Back**.
- Pin reset lives in the host's key settings, never one tap from the failure
  screen. They list the host's pins, each with its algorithm, fingerprint, and
  pin date, and each removal needs its own confirmation. After a reset, the next
  connection is a fresh [first contact](#first-contact-prompt).

## Authentication chain

The core checks the host key before any method, which russh and the OpenSSH
binary both require. The russh transport, which the app uses, then tries these
methods in order; the OpenSSH transport follows the user's ssh configuration.

1. **`none`.** Tailscale SSH authorizes by tailnet identity and ACL, and accepts
   `none`. The chain always tries it first. On a Tailscale SSH host, it's the
   normal way in, which is why no keys or agent are needed there.
2. **ssh-agent.** When `Host.identity_agent` names a Unix socket (such as
   1Password or Secretive on macOS) or `SSH_AUTH_SOCK` is set, the chain offers
   the agent's identities, user certificates included. Setting `identity_agent`
   to `none` skips agent authentication.
3. **The host's own key.** The chain offers it only when the host has one
   configured: a key imported into the Android app, which the core asks the app
   for by its id, as it does the device key. An imported RSA key (2048, 3072, or
   4096 bits), an ECDSA key (P-256, P-384, or P-521), or, from Android 17, an
   Ed25519 key goes into the Android Keystore where the phone's secure hardware
   holds it, and the Keystore signs with it. Otherwise an ECDSA or Ed25519 key
   is encrypted with a Keystore key, and an RSA key isn't imported. RSA signs
   with the server's best SHA-2 hash (SHA-512 when the server doesn't say),
   never SHA-1, and only in the Keystore or an agent: an encrypted RSA key is
   never offered (RUSTSEC-2023-0071). When the host's own key can't be read or
   is gone, the chain stops with `CredentialUnavailable`, as it does for a
   password, and the app asks for another key for that host. The chain never
   scans `~/.ssh/id_*`: offering keys unasked leaks public keys to any server
   that asks.
4. **The device key.** The chain offers the Android app's Ed25519 key only when
   the host uses Password authentication and the app has made the key. The app
   makes it when the user first copies its install command, in the Android
   Keystore where the secure hardware holds Ed25519 keys (KeyMint 2.0, at the
   TEE or StrongBox security level). Otherwise the core makes it, and the app
   encrypts it with a Keystore AES key, with its id as associated data. The core
   asks the app for the public half on reaching this step. It asks for a
   signature, or for the decrypted private half, only once the server accepts
   the public half. It drops a decrypted private half after one signature. A
   host without the key installed therefore costs nothing secret. The core wipes
   its parsed copy when it drops it, but, as with a password, the decrypted
   bytes also pass through Kotlin and FFI buffers, which aren't reliably zeroed.
   A key that's missing or can't sign is skipped, and the chain goes on. Only a
   key that's certainly gone is dropped: the Keystore no longer has it, or no
   key opens its envelope. The next copy of the install command then makes a new
   one. An error that may pass never costs the key. `allow_device_key`, on the
   FFI's `HostConfig` and the core's `Host`, carries this permission whether or
   not a password is saved, and is false for other host types and by default.
   Once the public half is installed on a host, the key signs in first, even
   with no saved password. Choosing Password authentication lets the app offer
   this stable public key to that host, and never to other hosts.
5. **Password.** The chain tries a password last, and only when the Android host
   has one saved, which the core asks the app for by the host's id. When a saved
   password can't be read, the chain stops with a typed `CredentialUnavailable`:
   lost when only the user can replace it, and busy when a retry may pass.
6. **Typed failure.** `AuthFailed` lists exactly the methods tried, such as
   `none, agent (3 identities)`, so the error message writes itself. The list
   names the password method, but never holds the secret.

The app never writes remote files, so the user installs the device key: the app
copies a POSIX shell command for sh, bash, or zsh. The command appends the key
to `authorized_keys` through a uniquely named temporary file, unless an
identical line is there, and after a newline if the last line lacks one.

### Saved passwords

Password sign-in is for hosts that can't be Tailscale SSH servers, such as
macOS. Only the russh transport on Android uses it: the OpenSSH transport never
collects passwords.

- The app stores each host's password in its secrets store, encrypted with an
  Android Keystore key, with the host's id as associated data.
- The FFI's `HostConfig` names a host's saved password by its id (`password_id`)
  and never holds it, and neither do the core's `Host`, its pool keys, or its
  session keys. The app's `CredentialSource`, which the core calls through its
  `Credentials` trait, hands the password over only when the chain reaches the
  password step. Once the device key signs in to a host, the chain never reaches
  its password.
- In Rust, the password lives only for that sign-in attempt, and is never
  persisted. The `Password` type redacts it in every `Debug` and `Display`. It
  isn't zeroed in memory, since it passes through Kotlin and FFI strings.
- A password keeps exactly what the user entered, even spaces alone: the app
  neither trims it nor applies Unicode normalization. The length and
  control-character limits still apply. Only an empty editor field keeps a saved
  password as it is.
- The device-key permission, the host's key id, and the password's id are all
  part of the core's host identity, so pooled connections never cross them.

A host save or delete changes the password first, and when that fails, the host
stays as it was. When the host then fails to change, the app puts the previous
password back, best effort. The steps run to the end even when a rotation
cancels the dialog. Two cases can't be put back: a previous password that
couldn't be read, where the failed edit keeps the new password rather than
clearing one that may be fine, and a put-back that fails itself.

A corrupt secrets store stays as it is, like every corrupt store, so the user
can retry. Deleting a host is the one exception: when the store is corrupt, the
delete removes the host anyway, and leaves any password the host had in the
unreadable store. The notice says that the store was left as it was.

A secret sealed under another Keystore key is lost for good, like one whose key
is gone, and the rest of the store stays readable. A password host then says to
edit it and enter the password again, and discovery offers to replace the API
token. Saving the secret again seals it under the app's key.

### Tailscale check mode

The `+password` username suffix is Tailscale's check mode, not password sign-in:
when a tailnet ACL requires a fresh browser check, ssh to `user+password@host`
makes Tailscale SSH deliver the check URL over a password-style exchange. TNTmux
passes the suffix through as typed, and never adds one. The OpenSSH transport
reads the check URL from ssh's error output, and the russh transport from the
server's auth banner. While the login waits, the russh transport offers the link
for opening only when the banner names Tailscale and the link is https to a
plain ASCII host, with no user info.

## Tests

- **Desktop verifiers:** the adversarial unit tests in the core's `hostkey`
  module, and `crates/tntmux-core/tests/live_openssh/hostkey_openssh.rs`, which
  checks fingerprints against `ssh-keygen -lf`, hashed entries against
  `ssh-keygen -H`, and, on a live test host, Tailscale's distributed keys
  against `ssh-keyscan`.
- **Android pin store:** device tests show that a first contact pins exactly one
  entry and a cancel writes nothing. A mismatch shows the hard-fail screen with
  no way to connect, and a key-type downgrade shows the warning variant. A reset
  needs a confirmation for each pin, and the next connection prompts again. The
  store survives process death, and backups leave it out.
- **Android's device key:** tests show that it's made in the Keystore where the
  hardware holds Ed25519 keys, and encrypted elsewhere. The app shows its
  fingerprint and where it's kept, and backups leave its file out. The core
  signs in with either kind before the password, and falls back when it can't
  sign.

```sh
cargo test --locked -p tntmux-core --features desktop-tools --lib hostkey
cargo test --locked -p tntmux-core --features desktop-tools --test live_openssh hostkey_openssh::
cargo test --locked -p tntmux-core --features transport-russh --lib transport::russh::
```
