# Typing and the keyboard

This part of the [user guide](user-guide.md) explains how to type into the
focused pane with the soft keyboard, its suggestions, the extra-keys row, and a
hardware keyboard, and how to paste.

## Soft keyboard

Focusing a tile never opens the soft keyboard. To open it, do one of these:

- In the drawer, tap **Show keyboard**.
- In the extra-keys row, tap **⌨**.
- Hold a finger at the desktop's bottom edge, just over the extra-keys row, and
  pull up. A sheet follows your finger, saying "Pull up for keyboard," and then
  "Release to show keyboard."

The keyboard follows focus to the next tile. It stays closed after you tap
**Hide keyboard**, clear focus, or hide it yourself.

## Keyboard suggestions

By default, the keyboard types into the terminal as into a password field. To
use the keyboard's swipe typing, autocorrect, and suggestions, turn on
**Settings** › **Keyboard** › **Keyboard suggestions**. Then:

- A correction goes as Backspaces, so use suggestions where Backspace deletes,
  such as at a shell prompt or in an editor's insert mode.
- The keyboard sees the line before the cursor, but its Backspace and delete
  gesture can't reach the prompt
  ([Shell prompts](user-guide-programs.md#shell-prompts)).
- Where there's no prompt, the keyboard app can read the whole line, a secret
  included. Turn suggestions off before you show secrets.
- To move the cursor, use the extra keys' arrows. Dragging along the space bar
  doesn't move it.
- A clipboard suggestion of several lines pastes as **Paste** does.

[Keyboard input](keyboard.md) explains how this works, and lists its
[limits](keyboard.md#limits).

## Extra-keys row

The extra-keys row sits on top of the soft keyboard. While a tile is focused and
the keyboard is hidden, the row stays at the bottom of the screen with **⌨**,
which opens the keyboard. **Settings** › **Keyboard** › **Keys while the
keyboard is hidden** turns this on or off. It's on by default.

The default keys are Termux's two rows: `Esc / - Home ↑ End PgUp` and `Tab Ctrl
Alt ← ↓ → PgDn`.

- Keys fire on release. To cancel a key, drag off it.
- Arrows, Backspace, Delete, PgUp, and PgDn repeat while you hold them.
- Tap **Ctrl**, **Alt**, or **Shift** to apply it to the next key, from any
  keyboard. Touch & hold it to lock it, and tap it again to release it.
- A macro key types its saved text, with each line break as an Enter.

Action keys work on the focused tile:

| Key                      | Action                                                          |
| ------------------------ | --------------------------------------------------------------- |
| **‹ Win**, **Win ›**     | Previous or next tmux window, or the tile that already shows it |
| **Split │**, **Split ─** | Pane split side by side, or top and bottom                      |
| **Zoom**                 | Pane zoom toggle                                                |
| **+ Win**                | New tmux window, in a new tile                                  |
| **‹ Tile**, **Tile ›**   | Previous or next tile                                           |
| **Full**                 | Fullscreen, or restore                                          |
| **⌨**                    | Keyboard toggle                                                 |
| **Cmds**                 | [Command palette](user-guide-desktop.md#command-palette)        |
| **Paste**                | Paste clipboard into the focused pane                           |
| **Unfocus**              | Clear tile focus (and exit fullscreen)                          |

## Edit the row

To open the row editor, tap the row's **…** key, or go to **Settings** ›
**Keyboard** › **Extra keys**. To reclaim space on the row, turn off
**Settings** › **Keyboard** › **Show edit button on extra keys** to hide the
**…** key (on by default). In the editor:

- Choose **1 row** or **2 rows**. A preview shows the result.
- To move or remove a key, select it under **Your keys**, and tap **Move left**,
  **Move right**, or **Remove**.
- To add or remove a key, tap it under **Modifiers**, **Keys**, **Navigation**,
  **Function keys**, **Symbols**, or **Actions**.
- To add a macro, tap **New macro…** under **Macros**. Enter a **Key label**, of
  up to 12 characters with no spaces at the ends, and the **Text it types**, of
  up to 1,024 characters. Then tap **Add key**. To change a macro, select its
  key and tap **Edit macro**.
- **Reset to defaults** restores the default row. **Save** keeps your changes.

## Hardware keyboard

Keys reach the focused pane with or without the soft keyboard. These include
F1–F12, Home and End, PgUp and PgDn, the numpad, AltGr, and dead keys.

From any keyboard, Ctrl with these characters sends Termux's control bytes:

| Keys                   | Byte                                     |
| ---------------------- | ---------------------------------------- |
| Ctrl+letter            | The letter's control character, as usual |
| Ctrl+Space, Ctrl+2     | `NUL`                                    |
| Ctrl+[, Ctrl+3         | `ESC`                                    |
| Ctrl+\\, Ctrl+4        | `FS`                                     |
| Ctrl+], Ctrl+5         | `GS`                                     |
| Ctrl+^, Ctrl+6         | `RS`                                     |
| Ctrl+_, Ctrl+7, Ctrl+/ | `US`                                     |
| Ctrl+8                 | `DEL`                                    |

**Keyboard shortcuts** bind any action to Ctrl, Alt, or Meta with a key, or to a
function key. To set one, go to **Settings** › **Keyboard** › **Keyboard
shortcuts**, tap **Set** beside an action, and press the shortcut. A shortcut
that another action had moves to the new one. Shortcuts act only while the
desktop shows with no panel over it.

**Prefix chords** work on a hardware keyboard only. Press Ctrl+B, and then one
of these keys:

| Key      | Action                                                   |
| -------- | -------------------------------------------------------- |
| `c`      | New window                                               |
| `n`, `p` | Next or previous window                                  |
| `%`, `"` | Split beside or below                                    |
| `z`      | Zoom                                                     |
| `x`, `&` | **Kill pane…** or **Kill window…**, after a confirmation |
| `,`, `$` | Window or session rename                                 |
| `:`, `?` | Command palette                                          |

Press Ctrl+B twice to send Ctrl+B to the pane. The app drops any other key. A
shortcut on Ctrl+B takes precedence over the chords.

## Paste

To paste, tap **Paste** in the selection toolbar, add the **Paste** action key
to the extra-keys row, bind a hardware shortcut, or use your keyboard's
clipboard or paste menu. The app pastes up to 1 MiB of plain text, bracketed
when the program asks for it. A toast explains a refusal.

For the exact rules, see
[Terminal input, keyboard, and commands](behavior/terminal-input.md).
