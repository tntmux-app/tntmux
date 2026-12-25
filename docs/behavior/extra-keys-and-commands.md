# Extra keys, shortcuts, and commands

This document specifies the extra-keys row and its macros, the actions that keys
and hardware shortcuts bind, and the command palette and prefix chords.
[Soft keyboard and IME](keyboard-and-ime.md) specifies the keyboard that the row
sits on.

## Extra keys and macros

A configurable row of keys sits on top of the soft keyboard while the keyboard
is open for the focused tile's terminal. Panels and the row editor hide it.

- The row stays, but does nothing, while that terminal can't take input (during
  a pane edit, during a window switch, or while not Live) or while the drawer is
  open. In the first three cases, termlib closes the keyboard, and the row goes
  with it unless it stays without the keyboard
  ([keys without the keyboard](#keys-without-the-keyboard)).
- Keys never take focus, so the terminal's IME view keeps the keyboard open.
- The Activity is edge-to-edge with `adjustResize` on every API level, so
  Compose receives IME insets before API 35 too.
- A key fires on release, and a drag away cancels it.
- Arrows, Backspace, Delete, PgUp, and PgDn repeat while you hold them: after
  400 ms, and then every 50 ms.
- Ctrl, Alt, and Shift arm for the next key when you tap them, and lock when you
  touch & hold them. The latch is termlib's shared modifier manager, so it also
  applies to the next IME or hardware key. It clears when the row hides or its
  pane changes.

Keys are libvterm keys or code points, so application cursor and keypad modes
and modifier encodings stay native. The exception is Ctrl with a character. For
every key, whether hardware, IME, or extra, termlib's `dispatchCharacter` sends
Termux's control byte:

- A letter's C0 byte, `i`, `j`, and `m` included
- `NUL` for space or 2
- `ESC` for `[` or 3
- `FS`, `GS`, and `RS` for `\` or 4, `]` or 5, and `^` or 6
- `US` for `_`, 7, or `/`
- `DEL` for 8

These bytes replace libvterm's `CSI … u` forms, which most programs don't read.
Shift has no effect on them, and Alt still prefixes Esc. Other characters with
Ctrl keep libvterm's encoding.

The catalog has these keys:

- Ctrl, Alt, and Shift
- Esc, Tab, Enter, Backspace, Insert, and Delete
- The arrows, Home, End, PgUp, and PgDn
- F1–F12
- The 32 ASCII symbols

The default is Termux's two rows: `Esc / - Home ↑ End PgUp` and `Tab Ctrl Alt ←
↓ → PgDn`. Keys share each row's width equally. A row whose keys would be
narrower than 36 dp scrolls instead.

The row editor opens from the row's **…** key (shown by default; hide it under
Settings › Keyboard › **Show edit button on extra keys**) or from Settings. In
it, you can:

- Choose one or two rows.
- Order keys: select one, and then move or remove it, or use the same
  accessibility actions.
- Add keys from their groups.

The editor shows a live preview. Its one save waits for the write's
acknowledgment, and a failed save keeps the draft.

The workspace stores the ordered, stable key ids, with null for the defaults,
and the row count. The row skips well-formed ids that the running build doesn't
know. A save from the editor drops them, and other saves keep them. Reads
normalize malformed ids and out-of-range row counts, and writes stay strict.

### Keys without the keyboard

The bottom-edge pull conflicts with gesture assistants such as Gemini's. So by
default, the row also shows while a focused tile's keyboard is hidden, at the
desktop's bottom (Settings › Keyboard › **Keys while the keyboard is hidden**).

- A 40 dp ⌨ key follows the row's **…** key (or sits at the row's end when the
  **…** key is hidden). ⌨ asks for the keyboard, as the **Show keyboard** action
  does. It goes once the keyboard is asked for or shows.
- The row keeps every configured key in order.
- With no tile focused, there's no row. A focused tile with no terminal yet,
  because it's connecting or needs attention, shows the row inert.
- Focusing a tile gives the row its room. So a Locate, the picker's reveal, and
  a title bar's snap fit the tile to the room that it gets once focused, above
  the row.
- A panel over the focused tile hides the row, and so does another route that
  hides the desktop. Both keep the row's room, so neither moves the desktop or
  fullscreen's fit.
- The bottom-edge pull starts from the desktop's edge, directly above the row.

With the setting off, the row appears with the soft keyboard. The benchmark
suite turns the setting off, so that runs compare across builds.

### Room for the row

The row is optional chrome. It gives way so that the focused tile keeps its
title bar and two terminal rows at the intended text size:

1. The configured rows collapse into one row that scrolls sideways.
2. The row hides if it still doesn't fit.

Hiding **…** reclaims its width. When the row has configured keys, it hides if
the width can't fit the visible side controls plus one minimum-width key; if all
keys are removed and no side button (**…** or ⌨) is shown, the row collapses
completely. The rule uses the window's available space, not its orientation.
Saved preferences don't change, and the configured layout returns when it fits.
A reflow cancels held touches and repeats, but keeps the same pane's modifier
latch. Hiding the row, or pointing it at another pane, clears the latch.

### The row and the GL surface

The row, and the alerts' strip on it, lie over the bottom of the GL surface. The
surface keeps the size that the window gives it.

- The desktop is laid out above the row in the same pass that shows or hides the
  row. It's laid out above the strip once the strip is measured.
- Keyboard insets also exclude logical space rather than resizing the surface.
  Keys, alerts, and panels move above the keyboard.
- No geometry change reopens the keyboard by itself.
- All input and accessibility bounds follow the logical desktop.
- Surface changes and Activity recreation never show a blank or wrong-size
  desktop
  ([surface changes and teardown](../rendering.md#surface-changes-and-teardown)).

### Macros

A macro key types its saved text into the focused pane through the paste queue.
The text goes unbracketed, with each line break sent as Enter (CR).

The editor's **Macros** group writes macros:

- **New macro…** takes a key label of 1–12 characters, with no spaces at the
  ends and no control characters. It also takes up to 1,024 characters of text,
  typed without autocorrect. **Add key** puts the macro last in the row.
- A selected macro's **Edit macro** changes it in place.
- Removing a macro's key deletes the macro.
- **Save** waits while a macro is being written.

The workspace stores the row's macros beside its ids, each id `macro_` and a
number. Reads skip invalid or duplicate macros, and writes stay strict.

## Shortcuts and bindings

You can rebind the supported keys, and the app saves your bindings. Bindings
don't promise arbitrary overrides of Android's system navigation, and you can't
rebind gestures.

Hardware keyboard shortcuts and extra keys each bind an action from a fixed
list:

- **tmux, on the focused tile:** next or previous window (or the tile that shows
  it), split side by side or stacked, zoom pane (a toggle), and new window. A
  split's new pane stays inactive in tmux but takes the app's focus. A new
  window opens as a new tile, as **+ New window** on a host's sessions screen
  does.
- **App:** next or previous tile, fullscreen, the keyboard, the command palette,
  paste clipboard, and clear tile focus. While fullscreen, the tile steps are
  fullscreen's swipe. Otherwise, they step through the desktop's tiles in
  fullscreen's order, and wrap around at the ends. Paste clears any active
  selection, queues the clipboard through the focused tile's paste queue, and
  snaps a scrolled-back pane to live once queued. Clear tile focus unfocuses the
  active tile (and exits fullscreen), hiding the keyboard and extra-keys row.

The actions are extra keys (`BindingAction`), with their own **Actions** group
in the row editor. The app saves them by id, like the other keys.

Hardware shortcuts (`SavedPreferences.keyBindings`, none by default) give each
action at most one shortcut, and each shortcut one action.

- A shortcut is Ctrl, Alt, or Meta with a key that isn't itself a modifier, or a
  function key (F1–F12) with any modifiers. Plain typing and Shift's capitals
  always reach the terminal.
- The right Alt alone is AltGr, which types, as termlib treats it.
- A shortcut matches its modifiers exactly.
- The Activity checks shortcuts before the view hierarchy sees the key, the
  focused terminal included. The IME sees hardware keys first.
- The press runs the action once. The app swallows its repeats and its release.
- A window step is skipped silently while the tile can't switch: while it's not
  Live, during a switch or an edit, or while it's covered.
- Shortcuts act only while the desktop shows and no panel or editor covers it.
- To set a shortcut, press it in Settings › Keyboard › **Keyboard shortcuts**.
  Back, volume, and the other system keys keep their meaning.
- Reads skip another build's actions or keys.

## Command palette and prefix chords

### Command palette

A tile menu's **Commands…** focuses the tile and opens a searchable list of
commands for it while the tile takes keys, listing **Exit tmux mode** at the top
when the pane is in one of tmux's modes, followed by the other bound actions
(except the palette itself and the keyboard toggle, whose label the drawer
shows) and the tile's renames and kills.

The palette's bound action opens the same list for whatever is focused.

- A command matches when each word of the search appears in its name, ignoring
  case.
- Each command shows its shortcut, if one is set.
- A chosen command closes the palette and runs on the focused tile, as its key
  would.
- With nothing to list, an empty search says "Focus a connected tile to see its
  commands." A search that matches nothing says "No command matches."

### Prefix chords

On a hardware keyboard, tmux's prefix, Ctrl+B, arms a chord while the focused
tile takes keys. Shortcuts match first. The next press runs tmux's default
binding for its character, and the app runs the same command:

- `c`: a new window
- `n`, `p`: the next and previous window
- `%`, `"`: a split beside or below
- `z`: zoom
- `x`, `&`: the tile menu's **Kill pane…** or **Kill window…**, after a
  confirmation
- `,`, `$`: a window's or session's rename
- `:`, `?`: the command palette

Ctrl+B again sends Ctrl+B through, as tmux's `send-prefix` does. Any other key,
or one with Ctrl, Alt, or Meta, is dropped, as tmux drops an unbound one.
Modifiers and system keys, such as Back and volume, keep the chord armed. The
app translates prefix chords to tmux commands itself, because `send-keys`
bypasses the server's bindings.

The chord belongs to the tile it was armed on. These disarm it:

- A move of focus
- Any bound action: a shortcut's, an extra key's, or the palette's
- A panel over the desktop
- The desktop hiding
