# TNTmux user guide

TNTmux shows your tmux sessions as tiles on an infinite desktop. Each tile shows
one tmux window with all its panes, laid out by tmux. The app drives tmux over
SSH in control mode, so your sessions live on the host. Closing a tile or the
app never kills a session.

The [behavior specification](behavior/README.md) gives the exact rules behind
each feature.

## Parts of the guide

- [Get started](user-guide-get-started.md): what you need, how to install the
  app, how to add a host and sign in, how to check its host key, how to open its
  sessions as tiles, and how to edit, delete, or discover hosts.
- [Tiles and the desktop](user-guide-desktop.md): the drawer, **Open tiles**,
  focus, moving and resizing tiles and panes, fullscreen, gestures, scrollback,
  selection and copy, the command palette, and the tile menu.
- [Typing and the keyboard](user-guide-keyboard.md): the soft keyboard, its
  suggestions, the extra-keys row, a hardware keyboard, and paste.
- [Programs](user-guide-programs.md): how a recognized program changes the
  keyboard and copy, and how to set up your shell's prompt and a program's own
  copy.
- [Sessions, recovery, and settings](user-guide-sessions.md): running in the
  background, reconnection, Exit, and each setting.

## Troubleshooting

- **You can't find a tile.** Tap **Locate** in the drawer, or tap the tile's row
  under **Open tiles** in the drawer. Three fingers always pan the desktop.
- **The keyboard won't open.** Focus a tile first. The bottom-edge pull is off
  while the drawer is open, or while the keyboard is already requested. Use
  **Show keyboard** instead.
- **The grip won't resize the tile.** The default resize needs a live tile.
  Otherwise, turn on **Scale content when resizing tiles**.
- **A tile shows Disconnected.** Tap **Resume** or **Choose session**.
- **A tile shows Terminal closed or Terminal unavailable.** Fix the cause that
  it names, and then tap **Retry**. If the tile says **Tailscale sign-in
  needed**, tap **Sign in**.
- **A tile says "Host settings changed."** Tap **Choose session**. The tile has
  no **Retry**.
- **A tile says "Choose an SSH key for this host."** Edit the host, and choose
  or import its key. Then tap **Choose session** on the host's tiles.
- **The app says tmux was not found on the host.** Install tmux, or put it on
  the `PATH` that SSH commands get
  ([What you need](user-guide-get-started.md#what-you-need)).
- **The host key changed.** Verify the new key on the host, and then remove the
  old pin in **Host key settings**
  ([First connection and host keys](user-guide-get-started.md#first-connection-and-host-keys)).
- **A Ctrl+B chord does nothing.** Only the
  [prefix chords](user-guide-keyboard.md#hardware-keyboard) work. Other tmux
  bindings aren't reachable. Check that no shortcut uses Ctrl+B.
- **A pane looks frozen.** Look for the **Throttled** / **Resume** pill (heavy
  output throttling), **Continue output** (if automatic flow-control recovery
  failed), an **Exit tmux mode** banner (another client put the pane into tmux
  copy or view mode), or **Sizing failed** with **Retry sizing**.
- **Exit is stuck.** The notification says "Cleanup failed" and asks you to
  retry Exit. Tap its **Disconnect all / Exit**, or tap **Retry Exit** in the
  drawer.
