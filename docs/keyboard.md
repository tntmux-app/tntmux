# Keyboard input

With **Keyboard suggestions** on, the terminal's editor is a full text field, so
an input method editor (IME) such as Gboard can swipe, autocorrect, and suggest
words. A line model in app code turns each IME call into keys for the remote
program. With the setting off, which is the default, the editor is a password
field: the IME sends plain keys through termlib's own connection, and the model
decides nothing.
[Keyboard suggestions](behavior/keyboard-and-ime.md#keyboard-suggestions)
specifies what the user sees, and
[ADR 0006](adr/0006-keep-keyboard-policy-in-app-code.md) records why the policy
lives in app code.

## Why there is no clean way

Android's input method contract assumes that the app owns the text buffer that
the IME edits. In a terminal, the text belongs to the remote program's line
editor, and the app can only send it keys and watch its screen. So the platform
editor's text is a shadow of the remote line, and the model turns each change to
that shadow into text, Backspaces, and Enter. The shadow can go wrong:

- The app doesn't always know where the editable input starts.
- Backspace isn't a delete in some modes, such as vim's normal mode.
- A Left arrow can switch a TUI's tab instead of moving a cursor.
- The program can count characters differently, as with combining marks.
- Other output can change the line, and the echo arrives late.

So each capability has a precondition, and falls back to plain keys without it.

## Where the code lives

| Part              | Code                                                                                                                                                                            | Role                                                                                                                            |
| ----------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Hook              | The _Delegate input connections to the workspace editor_ patch on termlib's `ImeInputView` in the [series](../android/termlib/patches/series)                                   | The request for each connection, buffer resets, shortcut restarts, and whether a key keeps the editor                           |
| Adapter           | [`TerminalKeyboard`](../android/termlib/src/main/kotlin/com/tntmux/terminal/api/TerminalKeyboard.kt), in `:termlib`                                                             | The full editor's `InputConnection`, with one model call for each IME call                                                      |
| Model             | [`TerminalKeyboardModel`](../android/terminal/input/src/main/kotlin/com/tntmux/terminal/input/TerminalKeyboardModel.kt), in `:terminal:input`                                   | Every key sent, and everything the IME is told                                                                                  |
| Context and watch | [`TerminalGlDesktopView`](../android/termlib/src/main/kotlin/com/tntmux/terminal/gl/TerminalGlDesktopView.kt)                                                                   | The line before the terminal's cursor, and the checks once output settles                                                       |
| Program plugins   | [`:programs`](../android/programs/src/main/kotlin/com/tntmux/programs), through termlib's `ProgramReader`                                                                       | A program's own input box, or the absence of editable text                                                                      |
| Plain editor      | `TerminalKeyboard.PlainConnection` wrapped by `termlibConnection`, in [`TerminalImeView.kt`](../android/termlib/src/main/kotlin/com/tntmux/terminal/termlib/TerminalImeView.kt) | The plain connection, for Keyboard suggestions off, the shortcut mode, password/no-echo prompts, and programs that edit no text |

The adapter needs termlib's internals, so it lives in termlib's module. It makes
no decisions and keeps no editing state. `TerminalKeyboard.kt` also declares the
types between the adapter and the model: `KeyboardModel`, `KeyboardLine`,
`KeyboardText`, `KeyboardOutput`, and `KeyboardKey`. The model uses only these
types and no Android ones, so plain JVM tests run it in milliseconds.

The desktop makes one `TerminalKeyboardModel` for each editor view. It holds
whether the line has settled, and which connection the desktop's checks reach.
Each connection gets a `TerminalLineEditor`, which holds the composition, the
IME's committed words, and whether the screen has confirmed them.

The IME's calls, the model, and the watch run on the main thread. The termlib
key handler queues each key on the emulator's command queue, which turns it into
bytes. A multi-line or oversized paste joins that queue, so it goes after the
keys before it. Both editors hold the 120 Hz refresh request while the user
types, refuse composing or replacement edits longer than 4 KiB
(`boundedTerminalText`), and route `commitText` payloads longer than 4 KiB
through the app's paste path (bounded at 1 MiB) instead of dropping them. Both
editors also route multi-line `commitText` payloads through bracketed paste
while the terminal accepts it. When no terminal takes keys, the desktop clears
the editor before removing it, so a plain editor's composition never flushes as
keys into a closed emulator. The plain editor's wrapper turns a deletion counted
in code points into termlib's deletion counted in chars, which sends a Backspace
for each.

The [termlib series](../android/termlib/patches/series) supplies the editor
hook, lets one editor view retarget its key handler when focus changes, and
keeps OSC 133 marks on their output rows.

## Capabilities

Each capability is a separate part of the model, with its own precondition, the
keys it may send, and a fallback.

| Capability                                                  | IME calls                                                                         | Sends                                                                                                                       | Fallback                                                                                   |
| ----------------------------------------------------------- | --------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| Typing and composition (taps, swipes, predictions)          | `commitText`, and `setComposingText` at the end                                   | The text as it changes, Backspaces for what a composition drops, and nothing for a commit of what is already composed       | —                                                                                          |
| Corrections (autocorrect, suggestion taps)                  | `setComposingRegion`, `replaceText`, or `deleteSurroundingText` then `commitText` | Backspaces back to the first changed character, then the rest                                                               | A restart, for a region or range past the editor's text                                    |
| Deletion at the end (the Backspace key, the delete gesture) | A DEL key event, `deleteSurroundingText`, and the gesture's `setSelection` range  | One plain Backspace per character, and nothing for the gesture's preview range                                              | —                                                                                          |
| Cursor moves (the space-bar glide)                          | A collapsed `setSelection` away from the end                                      | Nothing: the IME's cursor stays at the end, with a report of the move and the return                                        | Always the fallback ([Limits](#limits))                                                    |
| Edits away from the end                                     | An edit in a selected range or a re-opened word                                   | The editor's whole change: Backspaces back to where it differs, then the rest                                               | —                                                                                          |
| Modifier keys (Shift)                                       | A modifier's key event                                                            | Nothing, with the editor kept for the IME's next word                                                                       | —                                                                                          |
| Other keys (Enter, arrows)                                  | A key event                                                                       | The key, with the editor cleared until the line settles, and nothing for the IME's replay of a word it submitted with Enter | —                                                                                          |
| Multi-line commits (the clipboard chip)                     | `commitText` with line breaks and other text                                      | The app's bracketed paste, after the keys the same call sends                                                               | Typed text with an Enter for each line break, where the program turned bracketed paste off |
| Shortcut mode (a sticky Ctrl or Alt from the extra keys)    | Any, while the modifier is latched                                                | The modified key, through the plain editor                                                                                  | —                                                                                          |
| Emoji and surrogate pairs                                   | Any                                                                               | One Backspace per code point, with ranges widened to whole pairs                                                            | The combining-marks limit, for sequences with zero-width parts                             |

The adapter also pushes every change to an IME that monitors the text, such as
SwiftKey. For the IME's own Paste, the adapter calls the desktop's paste, which
ends the composition and then pastes.

## Checking the line

The editor holds the input before the terminal's cursor, without the prompt, up
to its last 1,024 UTF-16 units (`editableTail`). The desktop's `line` function
reads that input from a program plugin's `ProgramInput.Line`, or else from
`inputBeforeCursor`: OSC 133's command start, a unique generic prompt marker, or
the cursor's row.
[Keyboard suggestions](behavior/keyboard-and-ime.md#keyboard-suggestions) gives
the rules and the timings.

`watchCursorContext` runs the checks:

- After each change, once the line has been quiet for
  `IME_CONTEXT_SETTLE_MILLIS`, it calls `validate`.
- After input, the screen can still show the line before the echo, so
  `awaitLine` arms a longer wait: the model arms it when it sends keys or
  restarts the IME and when the IME sends a key, and the desktop arms it for
  hardware keys and input that bypasses the IME. The watch then waits for the
  line to stay unchanged for `IME_LINE_UNCHANGED_MILLIS`, or quiet past
  `IME_LINE_LIMIT_MILLIS`, and calls `holdSettledLine`. While the screen stays
  unchanged (or appends only mask characters such as `*`, `•`, or `·`),
  continuous typing keeps the original one-second deadline instead of postponing
  it on each keystroke. Until then a fresh editor starts empty.

A check compares the IME's committed words with the whole text before the
cursor, with five outcomes:

1. The text ends with the words: they're confirmed. An editor that held only the
   words typed since a key cleared it takes the whole line they end.
2. The text ends with the start of the words, as on a slow link: they stay.
3. The text is a tail of the text last echoed, then the words typed since, as in
   a scrolled input box: they're echoed.
4. Unconfirmed input (or a composition after the one-second wait) produced no
   echo, or echoed only mask characters: the editor clears and calls `noEcho`,
   which anchors the current row and unmasked prompt text and switches to the
   plain password editor until the cursor row, alternate screen, or line text
   changes.
5. Otherwise the words go: the editor clears, and the IME restarts with an
   editor that waits for the line. A composition at the end stays.

Before any character is typed, the desktop also switches to the plain password
editor proactively on primary-screen lines that look like a generic password
prompt (ending in `:` plus optional whitespace or mask characters, containing a
cue word such as `password`, `passphrase`, `passcode`, or `pin`, and carrying
neither an OSC 133 `COMMAND_INPUT` segment nor a shell prompt marker).

The editor takes the line only between edits: a check during a batch edit, a
composition, or the delete gesture's range takes it once the edit ends. Android
can make a connection and drop it unused, so the checks reach the connection
that the IME last called (`follow`), and a change of connection checks again.

## Program plugins

The model knows no program. A program that draws its own input box wraps its
rows itself, so the generic reading takes only the cursor's row. The focused
pane's plugin, a termlib `ProgramReader`, reads the box instead
(`ProgramInput.Line`), or says that no text is being edited
(`ProgramInput.Keys`), which makes the editor the plain one.
[Program plugins](program-plugins.md) describes the contract.

## Invariants

`KeyboardSimulation` checks these after every step, except where one says "by
construction":

1. **Backspace never dies.** A DEL key from the IME without a modifier or a
   selected range sends exactly one Backspace, whatever state the model is in.
2. **Nothing before the input start is touched.** No change deletes the prompt,
   and by construction none retypes it.
3. **The IME's cursor is the terminal's cursor.** The IME hears where its cursor
   is, and a collapsed cursor is at the end of the editor's text.
4. **It converges.** Once output settles, the editor's text is the input on
   screen, or nothing.
5. **Nothing is invented.** Every character sent comes from the IME's call or
   the editor's text, and the same calls and screens send the same bytes.
6. **Confirming changes nothing.** Committing what is already composed sends
   nothing.
7. **It is bounded.** No call sends more than its own size and a retype of the
   editor's text.
8. **Modifiers stay out.** A key with a sticky modifier isn't mirrored into the
   editor. By construction, the model's Backspaces carry no sticky modifier:
   `onImeDeleteBackward` sends none.

## Rules

A change has gone too far when any of these is true. The feature then stays at
its fallback: plain keys, which always work.

- It needs a fact about one program outside that program's plugin. Outside the
  plugins, the keyboard reads only generic signals: OSC 133, the generic prompt
  markers, and generic password-prompt cues.
- It needs a timer beyond the watch's waits. A plugin's gap before Enter, for
  which the core has tmux wait, is the one exception.
- It puts one IME's call sequence in the model. Such a quirk goes in the adapter
  with a name and a recorded trace, and the adapter holds at most three.
- It adds mutable state to the adapter, or changes a second capability's code.
- It can't be stated as a model operation that has an invariant and a recorded
  trace.
- It grows the code past manageable bounds: keep the termlib patch a small hook,
  keep the adapter thin and stateless, and keep each capability isolated and
  easy to reason about.
- Review keeps finding correctness problems in the same area. Simplify instead
  of patching again.

## Limits

[Keyboard suggestions](behavior/keyboard-and-ime.md#limits) lists the limits
users see, such as combining marks and modes. These follow from the code:

- **The glide moves nothing on screen.** The model keeps the IME's cursor at the
  end, so Backspace after a glide deletes at the terminal's cursor. Moving the
  terminal's cursor needs the text after it, which no generic signal gives.
- **The IME's other editing actions.** The adapter handles only Paste. Cut,
  copy, and the other context-menu actions fall to the platform's default, which
  does nothing.
- **Late echoes.** The model can miss an echo that begins more than a second
  after its input on a still line, or more than three seconds after it on a
  changing line. The IME's words then go, and a fresh editor takes the line.
- **Untraced input.** No recorded trace covers voice or composition
  ([Gboard traces](#gboard-traces)).

## Tests

```sh
scripts/dev/test.py KeyboardModelTest KeyboardModelTiersTest
```

### Model tiers

Both keyboard model suites live in `:terminal:input`.

`KeyboardModelTest` covers each IME call over `FakeImeEditor`, a stand-in for
the platform's editor in `:core:testing`.

`KeyboardModelTiersTest` runs the other tiers on the JVM. Its
`KeyboardSimulation` drives the model as the desktop does, with restarts, the
shortcut mode, and the watch, and sends the bytes to a fake program from
`KeyboardPrograms.kt`: a readline-like editor, a modal editor, a slow link, a
noisy screen, a soft-wrapped line, or an AI coding command-line tool's box or an
editor's long line read through its plugin. After every step it checks every
invariant, with no allowances for known gaps. It sets them aside only while the
editor or the line holds a combining or enclosing mark, a variation selector, a
lone surrogate, or text that isn't in NFC.

The tiers:

- **Programs:** what each fake program makes of the IME's line.
- **Negative matrix:** every capability after every other, on the plain line,
  the line soft-wrapped at 8 and at 13 columns, and each AI coding command-line
  tool's box. Each pair checks the invariants, the editor's text, and what the
  second capability does to the line.
- **Adversarial sequences:** 60 generated gestures for each seed, on a program
  that the seed picks, with batch, reorder, and duplicate mutations. Every pull
  request that runs the host lane runs 400 fixed seeds, in a few seconds. The
  nightly acceptance run's `keyboard-seeds` phase runs 20,000 fresh ones,
  through `scripts/android/run-keyboard-seeds.sh`.

A failing sequence prints its seed, and a sequence shortened by delta debugging.
Replay it:

```sh
TNTMUX_KEYBOARD_SEEDS=<seed> scripts/dev/test.py KeyboardModelTiersTest
```

`KeyboardSequences.program(seed)` (`KeyboardModelTiersTest.kt`) selects the
program with `java.util.Random(seed * 31 + 7)`. In `FramedScreen.misread`
(`KeyboardPrograms.kt`, formatted by `KeyboardSimulation.kt`), `it read ""`
occurs for both a `Generic` fallback (no box read) and an empty line before the
cursor (`Line("")`). Trace the reader before classifying a failure, and keep any
oracle allowance narrow to the specific ambiguous program and box shape.

In Robolectric, `DesktopKeyboardTest` checks the input types, the editor's
starting text, restarts, paste, and the plain editor.

### Gboard traces

`DesktopKeyboardTest#theDesktopsKeyboardReplaysRecordedGboardTraces` replays
recorded Gboard calls in Robolectric, on every pull request that runs the host
lane. The fixtures in
`android/feature/desktop/src/test/resources/gboard-traces/` were recorded on a
Pixel 5 running Gboard 18.4, with test words only.

To record a trace, use a test phone with Gboard and the Docker SSH harness
(`scripts/harness/build-image.sh`):

1. Build and install the trace APK (`scripts/android/gboard-trace.py build`) on
   a throwaway test device—it logs every typed byte, and
   `scripts/check-repo-policy.py` rejects committed trace logging. Reinstall a
   normal debug build afterward.
2. Start a harness container running a `$ ` bash tmux session `trace`, reverse
   port 2222 over `adb`, add the harness host in the app, and focus its tile.
3. Run `scripts/android/gboard-trace.py record SERIAL NAME STEPS --line TEXT
   --container tntmux-trace --session trace` (see the script's docstring for
   supported steps).

The recorder drives Gboard with taps and `uinput` finger paths and writes
`NAME.json`. Replay feeds each recorded screen and burst at its recorded time,
asserting emitted bytes, editor callbacks, input types, and pastes (waiting for
termlib's command queue via `awaitInputForTesting`). Re-record a trace when
Gboard's behavior or a model callback changes in a traced flow.

No trace covers composition or voice. Neither Gboard 18.4 on the phone nor 15.1
on the emulator composes in this editor, so the adversarial sequences cover
composition. A voice trace needs a person to speak. Set `TNTMUX_ANDROID_SERIAL`
to the phone's serial, and run `TNTMUX_ANDROID_GBOARD_LIVE=voice
scripts/android/run-device-tests.sh`. It sets up the trace and records while
someone says "hello world" into the phone.

### Live Gboard nightly

The real keyboard runs nightly on the emulator, in
[its own workflow](ci.md#live-gboard-gboard-liveyml), never on a pull request.
Run it locally with `TNTMUX_ANDROID_GBOARD_LIVE=1
scripts/android/run-device-tests.sh`. It builds the trace APK, boots a fresh
emulator with Gboard as its keyboard, and seeds one focused tile of a plain bash
in the harness (`GboardLiveSetupInstrumentationTest`).

Then `gboard-trace.py live` runs its `LIVE_CASES`, which type, swipe, correct,
delete, glide, and paste in bash, and type in vi's insert mode. Each case
records a trace, waits until the pane's line has been unchanged for 1.2 s and
the editor holds it, and asserts on tmux's record of the pane:

- The line is what the editor holds.
- Nothing follows the terminal's cursor.
- The case's own expectation. Swipe cases check for what Gboard committed, never
  for the intended word, with a capital after Shift. Autocorrect accepts either
  word, the suggestion tap its word with or without a space, the delete gesture
  any shorter start of its line, and vi any deletion. The rest check exact text.

To avoid flakes:

- The system image is pinned: API 36 Google APIs x86_64, revision 7
  ([toolchain pins](toolchain-pins.md#jvm-and-android)). Its Gboard,
  `15.1.08.726012951-preload-x86_64`, can't update, and the run refuses any
  other.
- The first case calibrates the key positions, and the run stops if it fails.
- A failing case fails the run, with a screenshot beside its trace, and isn't
  retried. Only reads of the device are retried, for about 15 s.

The emulator's Gboard sends no Shift key event, so only the phone's traces cover
Shift's handling. Verify keyboard and IME changes on the API 36 emulator in
addition to Android 14 devices: Android 15+ delivers `startInput`
asynchronously, and the emulator IME responds more slowly. That combination
exposes focus and interruption races that faster Android 14 phones can hide.

## Adding a capability

1. Write a failing case in `KeyboardModelTest`.
2. Add the capability to the model as a separate part with its precondition and
   its fallback.
3. Add its row to `capabilities` in `KeyboardModelTiersTest`, and any new calls
   to the generator's grammar in `KeyboardSequences`.
4. Record a Gboard trace of it, and add a case to `LIVE_CASES` if the emulator's
   Gboard can show it.
5. Check it against the [rules](#rules). If it crosses them, keep the fallback.
