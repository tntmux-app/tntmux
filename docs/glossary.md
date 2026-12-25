# Glossary

- **Control mode:** tmux's text protocol for machine clients. TNTmux speaks it
  over an SSH exec channel with pipe stdio. On the host, the tmux server and its
  stock client share a local socket.
- **Actor, lease, and output demand:** one Rust actor owns a session's control
  stream. A lease is a subscriber's handle to that actor. A lease's output
  demand selects which pane bytes it receives, and whether the session needs
  active liveness checks.
- **Session identity:** the tmux server's PID and start time, plus the session's
  creation time. It tells a saved session apart from a new one that reuses its
  numeric ID.
- **Snapshot, watermark, and rebase:** a snapshot is an authoritative view of a
  session, and its watermark is the sequence number it applies through. A rebase
  replaces a listener's old view with a new snapshot before it applies later
  events.
- **Window grid and tile:** the grid is a tmux window's rows and columns. A tile
  is the app's view of one window, with a rectangle, a text size, and its focus
  or visibility.
- **TOFU:** trust on first use. On first contact, the app asks the user to
  verify and pin the SSH host key. See
  [host keys and authentication](security/host-keys-and-auth.md).
