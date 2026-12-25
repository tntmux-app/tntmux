# Behavior specification

The [user guide](../user-guide.md) explains how to use TNTmux. These documents
specify what the app does, including what it saves and where its lifecycle
boundaries lie. The [architecture map](../../ARCHITECTURE.md) shows the code,
and the [decision records](../adr/README.md) explain the design.

- [Desktop and tile behavior](desktop.md)
  - [Tiles and layout](tiles-and-layout.md)
  - [Desktop gestures](desktop-gestures.md)
  - [Title bars, menus, and the drawer](menus-and-drawer.md)
- [Terminal input, keyboard, and commands](terminal-input.md)
  - [Soft keyboard and IME](keyboard-and-ime.md)
  - [Extra keys, shortcuts, and commands](extra-keys-and-commands.md)
- [Workspace visibility, connection ownership, and recovery](workspace-lifecycle.md)
  - [Visibility and battery](visibility-and-battery.md)
  - [Connection loss and the service](connection-and-service.md)
  - [Checked session identity and retry](session-identity-and-retry.md)
- [Saved workspace, hosts, and distribution](storage-and-hosts.md)
- [Host keys and authentication](../security/host-keys-and-auth.md)
