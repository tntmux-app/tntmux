# Desktop and tile behavior

The desktop is a small window manager. Each tile shows one tmux window, and you
place tiles freely on an infinite desktop. Navigation follows focus, with no
navigation mode. The [code map](../../ARCHITECTURE.md#android) shows where the
desktop's code lives. The decisions behind it are
[focus and freeform tiles](../adr/0003-focus-and-freeform-tiles.md) and
[one GL surface for the desktop](../adr/0004-render-the-desktop-on-one-gl-surface.md).

These documents specify the desktop:

- [Tiles and layout](tiles-and-layout.md) specifies the tiles and how the app
  sizes their windows:
  - [the tile model](tiles-and-layout.md#tile-model);
  - [freeform layout](tiles-and-layout.md#freeform-layout) and snapping;
  - [fullscreen's fit](tiles-and-layout.md#fullscreen-fit);
  - [pane layout and window sizing](tiles-and-layout.md#pane-layout-and-window-sizing),
    with the resize grip and text steps;
  - [clipped grids, panning, and cursor following](tiles-and-layout.md#clipped-grids-panning-and-cursor-following);
  - [clipping feedback](tiles-and-layout.md#clipping-feedback).
- [Desktop gestures](desktop-gestures.md) specifies focus and what each gesture
  does:
  - [focus and the empty desktop](desktop-gestures.md#focus-and-gestures);
  - [tile swipes](desktop-gestures.md#tile-swipes) in fullscreen;
  - [selection, scrolling, and links](desktop-gestures.md#selection-scrolling-and-links);
  - [the drawer's edge gesture](desktop-gestures.md#drawer-edge-gesture);
  - [pane divider resizing and rearranging](desktop-gestures.md#pane-divider-resizing-and-rearranging).
- [Title bars, menus, and the drawer](menus-and-drawer.md) specifies the chrome:
  - [the title bar](menus-and-drawer.md#title-bar) and
    [tile titles](menus-and-drawer.md#tile-titles);
  - [the theme and title bar colors](menus-and-drawer.md#theme-and-title-bar-colors);
  - [the tile menu](menus-and-drawer.md#tile-menu);
  - [Connections and adding tiles](menus-and-drawer.md#connections-and-adding-tiles);
  - [the workspace drawer](menus-and-drawer.md#workspace-drawer) and its panels;
  - [tile navigation](menus-and-drawer.md#tile-navigation).

[Terminal input](terminal-input.md) specifies the keyboard, the extra-keys row,
and the command palette.
