# Accept clipboard writes from the focused remote pane

- Status: Accepted
- Date: 2026-10-14

## Context

Programs in tmux can ask an outer terminal to copy text through OSC 52. Some
wrap the sequence in tmux's passthrough envelope. Control mode exposes the pane
bytes to TNTmux even with tmux's default clipboard and passthrough settings.

## Decision

Accept complete OSC 52 writes from the focused pane of the visible app during
live output, including wrapped writes and any selection target. Apply the app's
clipboard policy independently of the host's `set-clipboard` and
`allow-passthrough` options, which would block these copies by default.

## Consequences

The app writes sensitive plain text to the Android clipboard up to its 256
Ki-character cap. A cut or oversized copy is cancelled. Replayed output does not
copy, and applications cannot query the clipboard. See
[remote clipboard behavior](../behavior/terminal-input.md#remote-clipboard) and
the [control-mode client](../control-mode.md#passthrough-and-remote-copy).
