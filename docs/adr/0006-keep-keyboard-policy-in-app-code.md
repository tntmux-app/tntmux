# Keep keyboard policy and program facts in app code

- Status: Accepted
- Date: 2026-10-27

## Context

Keyboard suggestions need controlled fallbacks, and a model tested independently
of the device's IME. Upstream termlib keeps terminal emulation and its own
simple connection.

## Decision

Use one termlib hook for the keyboard, with separate capabilities in the app's
line model. Keep termlib pinned, and use the patch queue for monthly upgrades or
an earlier fix the app needs. Keep patches small. Drop each patch that upstream
supersedes, and shrink invasive patches to hooks, starting with the keyboard.
The 2026-11-06 program decision uses plugins for program-specific facts. The
2026-11-11 decision limits detection to passive observations of tmux and the
screen.

## Consequences

[Keyboard capabilities](../keyboard.md#capabilities) and
[keyboard suggestions](../behavior/keyboard-and-ime.md#keyboard-suggestions)
list the supported and fallback cases. Use the
[plugin contract](../program-plugins.md) to extend program support. The
[termlib patch series](../../android/termlib/patches/series) lists the keyboard
hooks and other changes to upstream.
