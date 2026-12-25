# Workspace visibility, connection ownership, and recovery

A workspace keeps its tmux sessions connected while you use other apps, does no
work for tiles you can't see, and finds each tile's session again after a
connection drops. The
[workspace ownership decision](../adr/0005-keep-the-workspace-alive.md) explains
why the app keeps the workspace alive.
[Performance and battery](../../ARCHITECTURE.md#performance-and-battery) lists
what these rules protect.

These docs specify the workspace's lifecycle:

- [Visibility and battery](visibility-and-battery.md): when hidden tiles pause
  their output, how a revealed tile catches up, which frames the desktop draws,
  and how sessions share one connection.
- [Connection loss and the service](connection-and-service.md): the foreground
  service that owns the sessions, automatic reconnect, the SSH connection, the
  workspace coordinator's cleanup, and the service's restarts and Exit.
- [Checked session identity and retry](session-identity-and-retry.md): the
  failures that need you, the reconnect sheet, the checked binding, and the
  retry worker's policy and status.
