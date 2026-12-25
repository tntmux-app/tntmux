# Soft keyboard and IME

This document specifies when the soft keyboard shows, and how the IME's typing,
corrections, and suggestions reach the terminal.
[Keyboard input](../keyboard.md) describes the code, and
[keyboard policy in app code](../adr/0006-keep-keyboard-policy-in-app-code.md)
explains the design.
[Extra keys, shortcuts, and commands](extra-keys-and-commands.md) specifies the
keys beside the keyboard.

## Showing the soft keyboard

The soft keyboard opens only when you ask for it. A change of focus keeps a
hidden keyboard hidden. These open the keyboard:

- The drawer's **Show keyboard** action, or its accessibility action
- The extra-keys row's ⌨ key, while the keyboard is hidden
  ([keys without the keyboard](extra-keys-and-commands.md#keys-without-the-keyboard))
- A pull from the desktop's bottom edge

The bottom-edge pull is the drawer's gesture, turned to the bottom edge:

- Hold a finger still for 300 ms within 32 dp of the desktop's bottom edge. A
  sheet peeks and follows your finger up.
- Release your finger more than 48 dp up, which is half of the sheet's 96 dp,
  and the keyboard opens.
- The left edge wins the corner.
- The bottom edge does nothing when no focused terminal takes input, while the
  keyboard is requested or showing, and while the drawer is open.

A requested keyboard follows focus to the next terminal that takes input. The
request ends in these cases:

- You choose **Hide keyboard**.
- Focus clears.
- The keyboard stays hidden for 500 ms on the terminal it opened for, as when
  you press Back or the keyboard's own hide key.

A brief hide during a focus handoff doesn't end the request. Neither does a
route over the desktop that hides a showing keyboard, however slowly the
keyboard returns afterward. The request survives Activity recreation.

A requested keyboard keeps input and presentation for the focused pane, when
that pane can take input, even when the viewport can't show the pane, an empty
viewport included. A terminal that only takes input has an empty rendering clip,
and no invisible gesture or accessibility targets. This exception ends with the
request, focus, route, or foreground ownership. Hidden tiles that aren't focused
keep their output-pause policy.

Without the soft keyboard, the focused terminal's hidden editor still takes view
focus, so hardware keys work. The Activity declares `stateHidden`, so launching
it never shows the keyboard for that editor by itself. When you return to the
app, Android restores the keyboard only if it was showing.

A dialog's text field, such as the palette's search or a rename, can leave a
real keyboard up as the dialog closes. Android then hands that keyboard to the
terminal's editor as the window takes focus back. On Android 15 and later, the
handover is asynchronous and comes after the window has focus. The desktop hides
a keyboard that nobody asked for at that moment, and whenever one comes up while
the window has focus. Android may drop a hide sent during the handover, so the
desktop checks again every 250 ms, up to four times, and hides the keyboard if
it's still up.

- **Cursor visibility on open:** opening the soft keyboard (or switching focused
  panes while it is open) shifts a transient, non-persisted keyboard camera and
  pans clipped grids minimally (including fullscreen while waiting on tmux's
  debounced resize) so the active cursor stays visible above the keyboard;
  manual camera movement suppresses auto-shifts until the keyboard hides or
  focus changes.
- **Popup focus loss:** while a non-drawer popup or dialog covers the desktop or
  window focus is interrupted, the desktop suppresses keyboard show requests,
  defers IME input restarts until focus returns, and freezes fullscreen refits
  so popups don't cause IME thrashing or resize flashes.
- **Same-pane reseeds:** keyboard editor state keys on the logical pane identity
  rather than emulator instance identity, so same-pane resize reseeds avoid
  redundant IME resets and never reopen a hidden keyboard.

## Keyboard suggestions

By default, the terminal's editor is a password field (`TYPE_NULL`, visible
password, and no suggestions), so the IME sends plain keys. Settings › Keyboard
› **Keyboard suggestions**, which is off by default, makes the editor termlib's
full editor, a plain text field. You can then use swipe typing, autocorrect, and
suggestions, in full-screen programs too.
[Keyboard input](../keyboard.md#where-the-code-lives) describes the hook, the
adapter, the model, and the plain editor.

### Typing and corrections

- The IME's composition reaches the terminal as it changes, so the terminal's
  echo is the only display.
- Added characters go as text.
- A change deletes back to where the text differs, and then types the rest. Its
  Backspaces are plain, whatever modifier the extra keys latched.
- A word committed as it was composed sends nothing more.

### The cursor

- The terminal's cursor stays at the end of the editor's text.
- When the IME moves its cursor away from the end, as Gboard's space-bar glide
  does, the app keeps the cursor at the end and tells the IME. After a glide,
  Backspace deletes what the terminal shows before its cursor. A glide that
  moves the terminal's cursor is a [known limit](../keyboard.md#limits).
- A range that the IME selects, such as the preview of its delete gesture, stays
  where the IME put it.
- An edit away from the end, in such a range or in a word that the IME re-opens,
  goes out as the editor's whole change. The app sends Backspaces back to where
  the text differs and then the rest, as termlib's commits already do. The IME's
  cursor then returns to the end, with the terminal's.
- A word that the IME re-opens is the composition from then on.

### Checking the IME's words

The IME may keep the last committed words so that it can replace them, as when
you tap a suggestion. The app keeps those words only while the focused terminal
shows them before its cursor. Before it compares, the app strips the echo of a
word being composed at the end of the line.

The app checks the words once output settles:

- After a change, it checks once the line has been quiet for 300 ms, as upstream
  termlib does.
- After input, it waits until the line has been unchanged for one second,
  because the screen may still show the line from before the input's echo. Input
  means the editor's own input, its keys (Shift included), a hardware key, or
  input that bypasses the keyboard. On a slow link, an earlier input's echo may
  arrive after the new input, and the line it shows may even end with the IME's
  words.
- On a line that keeps changing, such as one with a clock before the prompt, the
  app checks once three seconds have passed and the line has been quiet for 300
  ms. By then, the echo has begun.
- A watch that starts during that wait, as when focus moves on, waits too. Its
  three seconds count from its own start.

A check compares the IME's words with the whole line before the cursor, not only
with the command that the editor holds. A check that finds the words gone clears
them.

### Password and no-echo prompts

With **Keyboard suggestions** on, password and no-echo prompts switch out of the
full text editor into the plain password editor so the IME doesn't buffer,
autocorrect, or reset the keyboard layout while you type:

- On the primary screen, a line that ends with `:` (plus optional spaces, tabs,
  or mask characters such as `*`, `•`, or `·`), contains a generic password cue
  word (`password`, `passphrase`, `passcode`, or `pin`), and has neither an OSC
  133 command mark nor a shell prompt marker starts in the plain password editor
  immediately.
- On any other prompt whose terminal suppresses echo (such as `read -s` or a
  localized prompt) or echoes only mask characters, continuous typing keeps the
  original one-second wait deadline. Once that second passes with no echo, the
  editor switches once to the plain password editor and stays there without
  further restarts while you finish typing.
- The full editor returns automatically as soon as the cursor moves to another
  row, the terminal enters or leaves the alternate screen, or non-mask text
  changes on the line (including a late echo on a slow link).

The checks cover committed words only, and only once output is quiet. So input
that bypasses the keyboard ends the composition itself: an extra key, a macro, a
paste, a bound action, or the program's mouse. What was composed stays as typed,
and the IME starts afresh.

### The command in the editor

The editor also holds the command before the terminal's cursor, so the IME's
Backspace and delete gesture find text there even right after the keyboard
opens. The command is the cursor's logical line after the prompt, up to 1,024
characters. The app finds where the command starts in this order:

1. Where OSC 133 marked the command's start.
2. After a unique generic prompt marker (`$ `, `# `, `% `, `> `, or `❯ `) on the
   first row of a logical line that the terminal marked as soft-wrapped. The
   editor keeps that input across the visual wraps, without inserting
   whitespace.
3. On the cursor's row, after its first prompt marker if it has one, when the
   line has no marker or more than one.

The app never joins hard line breaks, or a program's own multi-line redraws,
into one editable region. A program plugin that knows the program's input box
reads it instead
([program plugins](terminal-input.md#program-plugins-and-keyboard-design)).

These rules keep the IME's cursor and deletions off the prompt. The shell
ignores Backspaces into its prompt but takes the edit's retyped rest, which
would garble the line.

A fresh editor starts with the command, and an editor that holds nothing else
takes it again at each check. Input that bypasses the keyboard, or a shortcut's
key, empties the editor until the next check. A restarted editor starts empty,
not with the command, in these cases:

- The line hasn't settled, so the editor doesn't start with the line from before
  the input's echo.
- The restart follows Enter's replay.
- The IME asks for text that's gone from the editor, such as a region or a
  replacement past its text.
- A check dropped the IME's words.

### Lines that programs draw

- An AI coding tool wraps its own input box, so its plugin reads the whole line
  ([program plugins](../program-plugins.md)). A word that wraps there echoes
  like any other.
- An editor's plugin reads the line as the editor marks it: vim's line wrapped
  by the terminal, emacs's continued with `\`, and nano's scrolled behind `<`.
- A reading can show only the line's end, with its start out of view, as in a
  scrolled box or one taller than the plugin reads. That reading echoes the
  IME's words when it is a tail of the editor's text as last echoed, followed by
  the words typed since. The text as last echoed is the line that the editor
  held, or its words once the screen ended with them. The editor then takes the
  reading at once.
- Where no plugin reads the line, a wrapped row read alone echoes the words only
  as such a tail. Otherwise, the editor drops them.
- The editor keeps the IME's words when the screen shows some of them past the
  line it held. The held line alone isn't their echo. The held line ends where
  the IME retypes, deletes, or re-opens text.
- Once the IME's words echo, an editor that holds only those words, because a
  key cleared it, takes the whole line that they end. A check during an edit (a
  batch edit, a composition, or the delete gesture's range) leaves that to the
  check after it.

### Bounds, Backspace, and the shortcut mode

- A multi-line commit leaves only its last line in the editor, the line the
  cursor is on.
- The 1,024-character bound also drops the start of the line that the editor
  held.
- A region or a replacement widens to whole characters.
- A Backspace at the editor's end, with nothing composed and no modifier (a
  sticky one included), deletes the editor's last character, as it deletes the
  terminal's. Other keys clear the editor.
- An IME deletion at the end is one plain Backspace per character, a surrogate
  pair included.
- The IME sees the editor's text as it sees any text field's, a full-screen
  program's line included.
- A sticky Ctrl or Alt from the extra keys makes the editor a plain one until
  its key, which is termlib's shortcut input. The IME then sends that key rather
  than composing it.
- The app never selects termlib's other shortcut input, an ASCII editor. That
  editor would hold nothing, because termlib sends whatever it types with the
  modifier.

### Multi-line and oversized text

Both the plain editor and **Keyboard suggestions** handle multi-line and large
IME commits (such as Gboard's clipboard chip) through paste:

- Text that the IME commits with line breaks and non-break content is sent as a
  bracketed paste, as **Paste** is. The paste joins the emulator's queue, so it
  goes after the keys that the same call sends.
- When the program has turned bracketed paste off, the app types multi-line text
  up to 4 KiB instead, with an Enter for each line break.
- Commits longer than 4 KiB route through the app's paste path (up to the 1 MiB
  paste limit) instead of being dropped silently.
- A line break alone is always Enter.
- The shortcut mode's text is always typed.

### Limits

- Corrections are Backspaces. A program that doesn't treat Backspace as a
  delete, such as an editor in normal mode, reads them as keys.
- Corrections count code points. Where a shell deletes a letter together with
  its combining marks, as readline does for Devanagari or Thai, a correction can
  delete too much.
