# Render the desktop on one GL surface

- Status: Accepted
- Date: 2026-10-18

## Context

The maintainer approved moving the desktop out of Compose, and asked for scroll
and rendering measurements to choose its replacement. The 2026-10-19 decision
reaffirmed the move after bounded damage reduced Compose's cost.

## Decision

The 2026-10-20 measurements selected one GL surface for the desktop, tiles, and
fullscreen. Glyphs keep Android's Paint, fonts, fallbacks, and emoji, with
termlib's shaping for shaped rows. Build toward the final desktop rather than
keep duplicate renderers. The 2026-10-21 decision keeps Compose for settings,
connections, and the other screens. Desktop popups may use Compose wherever that
is simpler, and show only while open. The desktop's frames never run Compose.
Inline images are out of the build.

The decisions of 2026-10-16 through 2026-10-18 request high refresh rates during
interaction, cap output-driven rendering as configured, and build accessibility
text only when it's needed. The
[visibility and battery rules](../behavior/visibility-and-battery.md) define
output pacing, watched tiles, and dormant rendering.

## Consequences

A Canvas copy of termlib's Compose row painter stays as the pixel-test oracle.
The system theme applies to Compose surfaces, bars, and desktop chrome;
terminals and the desktop background stay dark. See
[how rendering works](../rendering.md) and the
[theme and color rules](../behavior/menus-and-drawer.md#theme-and-title-bar-colors).
