# Terminal input, keyboard, and commands

Terminals open as workspace tiles. The design decisions are in
[focus and freeform tiles](../adr/0003-focus-and-freeform-tiles.md) and
[keyboard policy in app code](../adr/0006-keep-keyboard-policy-in-app-code.md).
The [Android code map](../../ARCHITECTURE.md#android) names the input adapters
and policy modules.

These documents specify how input reaches a terminal:

- [Soft keyboard and IME](keyboard-and-ime.md) specifies when the soft keyboard
  shows, and how the IME's typing reaches the terminal:
  - [showing the soft keyboard](keyboard-and-ime.md#showing-the-soft-keyboard);
  - [keyboard suggestions](keyboard-and-ime.md#keyboard-suggestions), with
    corrections, the cursor, the command in the editor, and the limits.
- [Extra keys, shortcuts, and commands](extra-keys-and-commands.md) specifies
  the keys beside the keyboard, and the commands that keys run:
  - [extra keys and macros](extra-keys-and-commands.md#extra-keys-and-macros);
  - [shortcuts and bindings](extra-keys-and-commands.md#shortcuts-and-bindings);
  - [the command palette and prefix chords](extra-keys-and-commands.md#command-palette-and-prefix-chords).

The sections that follow cover what a program can copy to the clipboard, and how
the program in a pane shapes input.

## Remote clipboard

A program in the focused pane of the visible app can copy text during live
output with OSC 52. When focus switches directly between two live panes in the
foreground, the previously focused pane keeps a 1.5-second foreground-only grace
window so an in-flight OSC 52 reply still lands on the clipboard; the grace ends
immediately on a copy from the new pane, backgrounding, clearing focus, or
hiding the desktop. The app treats plain and tmux-wrapped copies the same,
whatever selection target the program names:

- It marks the plain text sensitive.
- It caps a copy at 256 Ki characters, and cancels an incomplete or oversized
  copy.
- It ignores replayed copies and clipboard queries.
- It applies this policy whatever tmux's `set-clipboard` and `allow-passthrough`
  options say.

The [remote clipboard decision](../adr/0008-accept-remote-clipboard-writes.md)
explains why.

## Program plugins and keyboard design

Program recognition is passive. The app uses only tmux's pane command, title,
mode, and dead status, the order of their updates, and the screen of the pane
that takes keys. Beyond tmux's format subscriptions, the app sends no command to
identify a program: no `ps`, no tmux `run-shell`, and no SSH exec.

- A plugin describes input, the plain-keys mode, a gap before Enter, or copy
  rules.
- The keyboard model stays generic, and uncertain detection gets generic
  behavior.
- The title bar shows the recognized program. A tile's **Program…** overrides or
  turns off recognition for that pane, and Settings › Keyboard › **Recognize
  programs** turns it off everywhere. While tmux holds a pane in one of its own
  modes (`pane_in_mode`), a banner on the tile—along with the tile menu,
  **Program…**, and the Command Palette—offers **Exit tmux mode** (`copy-mode
  -q`) without auto-exiting passively.
- The desktop reads input boxes and editor lines through `TerminalScreenView`,
  in `:termlib`.
- When a plugin returns `Keys`, Keyboard suggestions uses the plain-keys editor.
- tmux keeps the gap that a plugin requests before Enter.
- Copy and Share use a plugin's result from `TerminalGlSelection.selectedRows()`
  when it has one.

The [program plugin contract](../program-plugins.md) describes the plugins.

One termlib hook gives the app's line model control of keyboard policy. Each
capability has preconditions and a plain-keys fallback. Model, adversarial,
recorded-trace, and live Gboard tests exercise those limits
([keyboard tests](../keyboard.md#tests)).
