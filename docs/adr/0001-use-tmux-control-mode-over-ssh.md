# Use tmux control mode over SSH exec

- Status: Accepted
- Date: 2026-07-18

## Context

The remote tmux server owns session state. Its binary client protocol passes
file descriptors over a local Unix socket, so forwarding the socket's bytes
doesn't support an ordinary attach. A forced SSH pty adds line-discipline
transformations and a raw-mode race.

## Decision

Use stock tmux's single-`-C` control mode on SSH exec channels with pipe stdio.
The host's tmux client speaks the local socket protocol to its version-matched
server. TNTmux consumes the text protocol, and renders on the phone. Ordinary
SSH is first-class, and Tailscale is optional.

The 2026-10-14 decision appends common tmux install directories to the remote
command's PATH without changing lookup precedence. This covers hosts whose
non-interactive SSH commands get a minimal PATH, including macOS.

The 2026-10-16 decision sets a byte threshold for rekeying, and leaves dormant
connections without timer-driven rekeys. The 2026-10-17 decision prefers
compression when the server offers it, with delayed compression first.
[The SSH connection](../behavior/connection-and-service.md#the-ssh-connection)
specifies the activity-aware heartbeat, the negotiated compression order, and
the accepted tradeoff.

## Consequences

TNTmux needs no remote helper, forwarded sockets, or pty. The transport quotes
arguments, and the core owns framing and command construction. See
[remote commands](../../ARCHITECTURE.md#remote-commands),
[transport](../../ARCHITECTURE.md#transport), and
[the control-mode client](../control-mode.md).

The design's boundary for any future host-side daemon is a Unix socket with mode
0600, owned by the invoking user. It would verify peer credentials through
`SO_PEERCRED` or `LOCAL_PEERCRED`.
