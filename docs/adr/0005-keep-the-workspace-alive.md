# Keep user-controlled sessions across Activity lifecycles

- Status: Accepted
- Date: 2026-10-11

## Context

Remote work must survive normal navigation, the lock screen, and network
changes. Disconnecting on background conflicts with using the Android app as a
daily driver.

## Decision

The app owns a foreground workspace and saved tiles, and Exit ends local
ownership explicitly. Output pauses for hidden tiles and in the background,
window-size pins release on backgrounding and according to the configured
multi-client sizing policy, and recoverable failures retry indefinitely. See the
[retry policy and operation-error distinction](../behavior/session-identity-and-retry.md#retry-policy).
The reconnect sheet keeps each tile's grid, text size, and placement when its
target changes, and restoration attaches a saved tile only when it's visible.

## Consequences

One coordinator owns admission, cleanup, and backoff. tmux sessions stay remote.
Background work obeys visibility and platform constraints. The
[workspace lifecycle](../behavior/workspace-lifecycle.md) and the
[durable Exit contract](../behavior/storage-and-hosts.md#deliberate-open-persistence)
define those boundaries exactly.
