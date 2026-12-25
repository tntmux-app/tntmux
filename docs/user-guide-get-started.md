# Get started

This part of the [user guide](user-guide.md) covers what you need, how to
install TNTmux, how to add a host and sign in to it, how to check its host key,
how to open its sessions as tiles, and how to manage your hosts.

## What you need

- **A phone** with Android 8.0 (API 26) or later.
- **An SSH server** on each host. Any SSH server works, and so does Tailscale
  SSH. Tailscale is optional.
- **tmux 3.2 or later** on each host. TNTmux looks for tmux on the `PATH` that
  SSH commands get, and then in the usual Homebrew, MacPorts, pkgsrc, Linuxbrew,
  Nix, and `~/.local/bin` locations.
- **An SSH user and a way to sign in**: Tailscale SSH, a password, or an SSH
  key. [Choose how to sign in](#choose-how-to-sign-in) describes each one.

## Install TNTmux

Releases are signed APKs on GitHub. [Installing](releasing.md#installing) says
how to install and upgrade, and how to check the APK's signer.

- An upgrade keeps your hosts, saved passwords and tokens, tiles, and settings.
- To switch between a development build and a release, uninstall the app first.
  Uninstalling deletes the app's data.

## Add a host

On a new install, the desktop is empty. To add your first host and open it as a
tile, follow these steps:

1. Touch & hold the desktop. The drawer opens.
2. Tap **Connections** (or **Add tile**).
3. Tap **Add host**. The host editor opens.
4. Fill in the fields, and tap **Save**. The new host appears in
   **Connections**.
5. Tap the host card to open its sessions.
6. In the **First connection** dialog, check the fingerprint, and tap **Pin &
   connect**
   ([First connection and host keys](#first-connection-and-host-keys)).
7. Tap a session or window, or tap **+ New session…**, enter a name, and tap
   **Create session**. The session's window opens as a tile on the desktop.

The host editor has these fields:

- **Name**, **Host or MagicDNS name**, **SSH port** (22 by default), and **SSH
  user**, which every host needs.
- **Authentication**: how the app signs in
  ([Choose how to sign in](#choose-how-to-sign-in)).
- **Favorite**: lists the host first.
- **Title bar color**: the title bar color of this host's tiles. **None** keeps
  the theme's color, and **Custom** takes any `#RRGGBB`
  ([Theme and title bar colors](user-guide-desktop.md#theme-and-title-bar-colors)).

**Connections** puts **Add host** at the top. Secondary **Discover** and **API
token** controls sit below it. Tap a host card to open its sessions, or tap its
**⋮** menu for **Edit**, **Host keys**, **Favorite** or **Unfavorite**, and
**Delete**. Hosts that have open tiles show an **N open** badge.

### Choose how to sign in

Choose one of these under **Authentication**:

- **Tailscale SSH (none)**: the app sends no credentials, and Tailscale SSH
  decides who gets in. The phone must be on the tailnet.
- **Password (device key tried first)**: the app tries its own device key first,
  and then the **SSH password**.
- **SSH key**: the app signs in with a key that you imported.

[Host keys and authentication](security/host-keys-and-auth.md) gives the
security policy behind each one.

#### Passwords and the device key

The **SSH password** field's eye shows or hides what you type. When you edit a
host, leave **SSH password** blank to keep the saved password.

To sign in without the password, install the app's device key on the host:

1. Tap **Copy key-install command**. The first copy makes the device key.
2. Paste the command into sh, bash, or zsh on the host. The command doesn't work
   in fish.

The command adds the device key to `~/.ssh/authorized_keys`. After that, the
host doesn't need the password. The editor shows the device key's fingerprint
and where it's kept: in the phone's secure hardware, or encrypted with a
hardware key.

#### SSH keys

Under **SSH key**, choose one of your imported keys, or tap **Import key…** to
import an OpenSSH, PEM, or PuTTY key file.

- An encrypted key asks for its passphrase, which the app doesn't keep.
- RSA keys (2048, 3072, or 4096 bits) import only where the phone's secure
  hardware can hold them. ECDSA and Ed25519 keys import on any phone.
- A key takes its name from its comment, or else from its file's name. The
  chosen key shows where it's kept.

To manage your keys, open **Settings** › **SSH keys**
([Settings](user-guide-sessions.md#settings)).

## First connection and host keys

The first time the app connects to a host, the **First connection** dialog shows
the host, port, key type, and SHA-256 fingerprint. Check the fingerprint on the
host, for example with `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`. If it
matches, tap **Pin & connect**. Otherwise, tap **Cancel**.

A tile that waits for your decision shows **Verifying host**. When a pinned host
offers a key of a new type, the dialog is a **Host key type warning** instead.

When a host's key changes or is revoked, the tile and the host's sessions screen
show **Host key mismatch** or **Revoked host key**. Both show the pinned
fingerprint and the presented one. The app refuses to connect, and never
retries.

To see a host's pins, tap **Host key settings** on a mismatch or revoked-key
screen, or tap **⋮** › **Host keys** on a host card or on the host's sessions
screen. To reset a pin, tap **Remove pin…** beside it, and then **Remove pin**.
The next connection is a first contact again. Remove a pin only when you know
why the key changed.

## Open sessions and windows as tiles

In the drawer, tap **Add tile** or **Connections**, and then tap a host card to
list its tmux sessions and windows.

- Tap a session header to open its current window, or tap a window row under the
  session to open that specific window.
- **✓** marks a window that already has a tile, and **Open** shows beside it.
  Choosing that window reveals its tile instead of adding another.
- To start a new session on either an empty or a populated host, tap **+ New
  session…**, enter a name, and tap **Create session**.
- To add a new window to an existing session, tap **+ New window** inside that
  session's card, optionally enter a name, and tap **Create window**.
- **Refresh** lists the sessions again, and pulling down refreshes the list.

Use **Back** (or Android's back gesture) on **Connections**, **Settings**, and
their subscreens to step back one screen at a time through the workspace drawer.
Tap **Done** in the top-right corner of any menu screen to jump straight back to
the desktop.

## Manage hosts

### Edit or delete a host

To change a host, tap **⋮** › **Edit** on its card in **Connections**, or tap
**⋮** › **Edit host** on the host's sessions screen. If connecting to a host
fails, its sessions screen also offers **Edit host** inline.

To delete a host, tap **⋮** › **Delete** on its card in **Connections** (or
**Delete** inside the host editor), and then tap **Delete host**.

### Find hosts on your tailnet

Discovery is optional, and needs a Tailscale API token. To add a tailnet device
as a host, follow these steps:

1. In **Connections**, tap **API token**, enter the token, and tap **Save**. The
   button then reads **API token ✓**.
2. Tap **Discover**. Your tailnet's devices appear under **Tailnet
   suggestions**.
3. Tap **Add** beside a device. The host editor opens with the device's name and
   address filled in and **Tailscale SSH (none)** selected.
4. Tap **Save**.

The app uses the token only to list devices, and never shows it again. To
replace the token or **Clear** it, tap **API token ✓**. If Tailscale rejects the
token, or the app can't read it, discovery says so. It then offers **Settings**
to replace the token. A rejected token might have expired, or might lack device
access.

### Sign in to Tailscale SSH

If Tailscale SSH runs in check mode, Tailscale might ask you to sign in again,
for example after a host reboots. A tile or list that waits for this shows
**Sign in**. After you sign in, the waiting connection continues on its own.
