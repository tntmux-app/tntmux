# Claim remote tmux window size on macOS pointer hover

- Status: Accepted (alpha)
- Date: 2027-01-02

## Context

TNTmux users frequently keep remote tmux sessions open simultaneously across
macOS windows, Android phones, and other desktop terminals. Because tmux sizes a
window with `window-size manual` once a client calls `resize-window`, holding
pins for every open macOS window simply because the app is running fights other
clients. Conversely, requiring a click before a visible macOS window claims its
size adds friction when checking a terminal beside an editor or browser.

## Decision

Drive each macOS window's tmux window-size pin from pointer hover and keyboard
focus, independently of whether TNTmux is the frontmost app:

- **Background hover claims size only.** Each terminal view installs an
  `NSTrackingArea` with `.mouseEnteredAndExited`, `.activeAlways`, and
  `.inVisibleRect` (never `.mouseMoved` in the background, avoiding per-pixel
  wakeups). Hovering over an exposed, top-most TNTmux window claims its tmux
  window size (`resize-window`) even while another macOS app is active, without
  stealing macOS keyboard focus. Typing keeps standard macOS click-to-focus.
- **Hover-in debounce and occlusion guard.** Entering a window verifies that the
  TNTmux window is top-most under the pointer (not covered by another window,
  menu, or sheet) and waits through a short debounce (default 200 ms) before
  sending `resize-window`, so sweeping the pointer across a window does not
  steal size from another client.
- **Hold while hovered or focused.** A window holds its pin while the pointer
  remains inside it or while it is macOS's key window.
- **Graceful and immediate release.** Once a window is neither hovered nor
  focused, it releases back to `window-size latest` after a configurable grace
  delay (default 10 s). Returning hover or focus within the grace cancels the
  release with zero tmux traffic. Minimizing, full occlusion, switching to
  another Space, display sleep, screen lock, system sleep, closing the window,
  or quitting releases the pin immediately and cancels all timers.
- **Passive edit ownership and user controls.** While a window is passively
  following tmux's size, it claims edit ownership through
  `SessionHandle::claim_window` without calling `resize-window`, so pane edits
  and renames still work without disturbing other clients. Settings expose
  **Hover and focus** (default), **Focus only**, and **Always pinned while
  visible**, plus per-window **Fit to window** and **Follow window size** menu
  overrides. Resizing a macOS window recomputes columns and rows directly at the
  window's font size rather than scaling rendered glyphs.

## Consequences

- Multi-client sessions stay cooperative across macOS, Android, and plain SSH
  terminals without background resize contention.
- Zero background pointer-move wakeups or idle timers run while windows are
  minimized, occluded, or asleep. This preserves the
  [battery invariants](../behavior/visibility-and-battery.md) and
  [ADR 0007](0007-preserve-performance.md).
- Implementation reuses the existing per-window sizing lease in
  [the control-mode client](../control-mode.md#window-sizing). See the full
  state machine in the
  [macOS design](../macos/design.md#hover-and-focus-sizing).
