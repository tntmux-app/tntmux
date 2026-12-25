# Use a focus-driven, freeform Android workspace

- Status: Accepted
- Date: 2026-10-11

## Context

The app is a phone daily driver for stable remote tmux sessions, where fixed
split layouts and magnifiers restrict freeform multi-window navigation.

## Decision

Start with Android. Give the user freeform overlapping tiles on one infinite
desktop, independent window-grid intent, and a stable camera. An unfocused
desktop routes gestures to the workspace. A focused terminal receives terminal
gestures, and three fingers still pan the desktop. Fullscreen provides a
temporary fitted grid with horizontal two-finger swipes between tiles and
per-tile temporary text sizes. Title bars and body buttons act on the first tap,
while terminal content requires a focus tap first. Resize grips and grid-pan
marks appear only on the focused tile, and desktop zoom uses pinch or one-finger
tap-and-drag.

## Consequences

By default, grips change columns and rows and keep the text size; Scale content
keeps the grid. Text size steps change both the grid and the text. Window and
pane topology still comes from tmux. See the
[desktop behavior](../behavior/desktop.md) and
[terminal input](../behavior/terminal-input.md).
