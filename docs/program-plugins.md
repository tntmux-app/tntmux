# Program plugins: typing, copy, and paste that know the program

A program plugin recognizes the program that runs in a pane, and adapts typing,
copy, and paste to it. The tile's title bar shows the active plugin, and the
user can choose another plugin or turn it off. Each plugin keeps one program's
facts together, shares [helpers](writing-program-plugins.md#shared-helpers) with
other plugins where they fit, and uses open standards where they exist.
Recordings of the real programs test those facts.

Plugins cover the shells bash, zsh, and fish; the editors vim, Neovim, emacs,
and nano; the pagers less, man, and more; tmux's own modes; and the AI coding
agents Claude Code, Codex, OpenCode, Gemini CLI, Copilot CLI, and Antigravity
CLI.

This doc describes the rules and the contract that every plugin keeps, how a
pane gets its plugin, and where the app uses it. Two docs go with it:

- The [program reference](program-reference.md) gives what was measured of each
  program, the standards that the plugins use, each plugin's facts, and the
  limits.
- [Writing and testing program plugins](writing-program-plugins.md) gives the
  shared helpers, how to add a plugin and record its fixtures, and the test
  tiers.

For the behavior that users see, read the
[terminal input behavior](behavior/terminal-input.md#program-plugins-and-keyboard-design).

## Why the generic keyboard can't do this

The keyboard's model ([Checking the line](keyboard.md#checking-the-line)) keeps
a shadow of the line that the program edits. It learns where that line starts
from generic signals only: OSC 133's marks, a generic prompt marker (`$ `, `# `,
`% `, `> `, `❯ `), and the terminal's own soft wraps. It knows no program
([Rules](keyboard.md#rules)).

Programs that draw their own input box break each of those signals:

- Their prompt glyph isn't a marker: Codex's is `› `, and Claude Code's is `❯`
  followed by a no-break space.
- They wrap their own rows, which the terminal sees as separate hard rows, each
  indented under the box.
- They have their own input rules, such as Codex's paste detection.

So the model takes the cursor's row alone, including the prompt glyph and the
indentation, and loses the words before a wrap. No generic signal can say where
such a box starts or how its rows join. Only knowledge of the program can, and a
plugin holds that knowledge.

## Rules

These rules amend the keyboard's [layers](keyboard.md#where-the-code-lives),
[rules](keyboard.md#rules), and [limits](keyboard.md#limits):

- **Program facts live only in plugins.** A screen layout, a key's meaning, or a
  program's own timing rule goes in that program's plugin, with its source cited
  and a recording of the real program that shows it. The keyboard's model holds
  none. It takes a reading that shows only the line's end by a generic rule: the
  reading is the words' echo when it's a tail of the editor's text as last
  echoed, then the words typed since. The last echo is the line that the editor
  held, or its words once the screen ended with them, so only words not yet
  echoed count ([Checking the line](keyboard.md#checking-the-line)).
- **A plugin supplies facts, never bytes.** What the keyboard sends stays the
  keyboard model's and the core's decision.
- **Detection is passive.** Identify programs from tmux's subscribed pane facts
  and the screen of the pane taking keys. Run no other command on the host to
  identify a program: no `ps`, no tmux `run-shell`, and no separate SSH exec.
- **Uncertain means generic.** A plugin acts only when its program is detected
  and its own reading of the screen succeeds. Otherwise the generic behavior
  runs.
- **One timer.** A plugin may name a gap before Enter, which tmux keeps on the
  server ([Where it plugs in](#where-it-plugs-in)). Plugins add no other timer,
  and the keyboard's settle window is the same with or without a plugin.
- **Mode detection and multiline input** belong in a plugin, where a recording
  of the real program shows the behavior.
- **Keep plugins small and data-focused:** shells, pagers, and tmux modes are
  small fact declarations, editors add minimal line-joining logic, and AI coding
  agents reuse `ProgramScreens.kt` (`BoxReader`) and add only their wrap rules.
  Keep program facts completely out of the keyboard model.

## The contract

The Gradle module `:programs` owns `com.tntmux.programs` and its coverage gates.
[`ProgramPlugin`](../android/programs/src/main/kotlin/com/tntmux/programs/ProgramPlugin.kt)
extends termlib's `ProgramReader` (declared beside `ProgramInput` and
`TerminalScreenView` in `:termlib`, since the keyboard seam reads them). Each
plugin declares its stable `id`, title-bar `label`, normalized command names or
matcher (`commands` / `claims`), optional OSC 0/2 `titles` regular expression,
screen box matchers (`recognises` for framed boxes, `resembles` for unframed
ones), `input(screen)` (`ProgramInput.Generic`, `Line`, or `Keys`), optional
`enterGapMillis`, and optional selection `copy(selection)`.

`requiresInputRecording` and `inputInBox` on `ProgramPlugin` are test-contract
flags only: `ProgramReplayTest` checks that plugins with
`requiresInputRecording` have recordings and that `inputInBox` recordings show
the plugin's box. Neither flag changes runtime behavior.

Each part of the app has its own job:

- **A plugin** owns its program's facts, and only those: how the program is
  recognized, where its input is on the screen and how the rows join, how it
  draws a line that a copy must join, and how long it needs Enter kept apart.
  Each fact cites its source, and a recording of the real program backs it.
- **`PanePrograms`** owns which plugin a pane has: what tmux has reported about
  the pane and in what order, what its screen has shown, the user's choice, and
  the Settings switch. It chooses none where two plugins have evidence
  ([Detection, overrides, and the title bar](#detection-overrides-and-the-title-bar)).
- **termlib** owns the screen, which it lends a plugin to read, and the
  keyboard's editor, which it sets from that reading: the full editor, or the
  plain one for `Keys`, restarting the keyboard when that changes. It copies
  where a plugin doesn't.
- **The keyboard model** owns checking the keyboard's words against the screen's
  echo, and restarting the keyboard where they don't appear. A plugin never sees
  the keyboard.
- **The core** owns which bytes are sent and when, including the gap before
  Enter.

The app's graph gives `Programs.all` to each tile's controller, whose
`PanePrograms` chooses from it, and the tile's Program… dialog lists the
selectable plugins from that set (omitting `TmuxModes`, which only tmux enters).
So all panes share each plugin's one instance. Keep a plugin's decisions
repeatable for the pane facts, screen, or selection it's given, and keep a
pane's history and choice in its `PanePrograms`. A plugin can memoize a pure
read against all of its inputs, as `BoxReader` does, as long as a cache hit
gives the same result as a fresh read, whichever pane's screen came before.
Prefer immutable state, and never keep a borrowed screen or selection. In the
app, only the UI thread reads a plugin's input, while `PanePrograms` can call
`recognises` and `resembles` from any thread, so keep those two free of mutable
state. Host tests can call `input` from parallel worker threads, so publish any
memoized `input` entry safely across threads (for example, by storing an
immutable entry in a `@Volatile` field, as `BoxReader` does).

## Detection, overrides, and the title bar

- **Resolution (`PanePrograms`, one per tile's controller):** `PanePrograms` is
  the one place that chooses a pane's plugin. The controller reports what tmux
  says about each pane (`report`) and what the screen of the pane taking keys
  shows (`observe`). Everything else asks `PanePrograms` for a pane's plugin:
  the chip, the keyboard's reader, and the keys' Enter gap. A pane's choice
  wins. Otherwise `Programs.detect` decides from what tmux reports now and what
  the pane's history says (`PaneEvidence`), in this order:
  1. **A pane in one of tmux's modes** gets only the tmux-mode plugin, whatever
     its choice, since tmux takes its keys whatever runs in it. A dead pane
     (`remain-on-exit`) reports no command, so it gets none.
  2. **A plugin's own name is final,** unless the plugin is a shell's. The name
     is the command without what an install adds (`Programs.normalize`), such as
     npm's native `claude.exe`, or Nix's `.nvim-wrapped`, which macOS cuts to 15
     bytes. macOS names a process by its file, after following links, where
     Linux uses the name it was run as. No two plugins claim a name.
  3. **Any other name** (`node`, Claude Code's version number on macOS, `ssh`,
     `mosh-client`, or `docker`) hosts a program. It gets the plugin whose box
     the screen shows now. Otherwise it gets the plugin whose box a screen
     showed after the command started, while the title is that program's.
     Otherwise it gets the one plugin with a fresh title. Otherwise it gets the
     plugin whose unframed box the screen shows now (Codex's).
  4. **A shell's name** gets the shell, unless another plugin's box is on the
     screen now, or was after the command started and the title is still that
     program's. A title alone never overrides a shell, since a script can run
     other programs under it.

  Where two plugins claim a name, or match the same signal, the pane gets none:
  uncertain means generic, with no label.
- **Three signals, each kept loose:** A program's name, title, and box each
  change with its releases, but rarely all at once. So a plugin declares each
  one by what has lasted (a title's prefix or suffix, or a box's frame, never
  exact text), and the replay test checks each alone
  ([Test tiers](writing-program-plugins.md#test-tiers)). The plugins that can
  return plain keys (the pagers, tmux's modes, and Neovim) declare no title and
  no box. Only a name or tmux's mode gives them a pane, since plain keys in the
  wrong program type commands.
- **A fresh title:** tmux reports a pane's command before its title in each
  tick, since it walks a client's subscriptions in name order (tmux 3.2a to
  3.8). So a title reported after the command last changed was set by what runs
  now. A title reported with its command in one report, as a seed gives, or for
  a pane not seen before, counts too. tmux also reports both again, unchanged,
  when it starts reporting a pane afresh (a seed, or waking from dormancy), so
  `PanePrograms` compares values, and a title keeps its age. Every AI coding
  agent clears its title as it ends (Copilot CLI pops it from tmux's title
  stack), so only one that crashed leaves its title, and the next command makes
  that title stale.
- **A box shown after the command started** still counts while a dialog covers
  it, as long as the pane's title, fresh or stale, is its program's. The program
  clearing its title as it ends, restoring the title from before it (Copilot
  CLI), or a shell setting its own title ends that. Codex sets no title of its
  own, and neither does a program with its titles turned off, so their boxes
  count only while they show. A screen without the box, as in a redraw, takes
  the box off the screen only once the next screen is without it too. Only a
  pane whose name isn't final needs its screen read.
- **Screens:** while the name of the pane taking keys isn't final, the
  controller gives its `PanePrograms` that pane's screen as termlib publishes
  it, at most every 250 ms, and again once a screen has shown that long. So a
  box missed in a redraw is back by then, and one gone for good is missed twice.
  The controller gives none once that ends or the keys leave the pane
  ([Where it plugs in](#where-it-plugs-in)).
- **The label** is the plugin's, inside the tile's title chip, for the pane
  taking keys. TalkBack reads it with the chip.
- **"Program…"** in a live tile's menu chooses Automatic, which shows what was
  detected, Off, or any selectable plugin (omitting tmux's modes, which tmux
  itself enters). The choice holds for that pane while its command stays the
  same, and goes for good once the command changes, so the next program there,
  or the same one run again, is recognized afresh. While the pane is in one of
  tmux's modes, the dialog explains that tmux is taking keys and offers **Exit
  tmux mode** (`copy-mode -q`) while locking the radio rows; the tile also shows
  a prominent banner with **Exit tmux mode** (even with **Recognize programs**
  off), and the tile menu and Command Palette offer the same action.
  `PanePrograms` keeps the choice in memory only, as it keeps the panes. The
  dialog waits until tmux has reported the pane's program, and closes with its
  tile.
- **Settings › Keyboard › Recognize programs** (on by default) controls all
  plugins. Each tile's `PanePrograms` reads the current app preference through
  its collection coordinator.

## Where it plugs in

- **The screen (termlib module, `TerminalScreenView.kt`):** a public, read-only,
  lazily read view of the snapshot's rows (`TerminalRows`): their dimensions;
  `text(row, from, to)`, which counts a wide character once and shows an empty
  cell as a space; `softWrapped(row)`, which says whether the terminal wrapped
  text written past the row's end; and `inverse(row, column)`, for reverse
  video. The view also gives the cursor, with its style as DECSCUSR numbers it.
  `TerminalSnapshot` stays internal.
- **The screen as evidence (`TilePrograms.kt`):** termlib's
  `TerminalEmulator.screens()` gives each screen that a terminal publishes as a
  `TerminalScreenView`. Each controller watches its pane taking keys while the
  pane's name isn't final (`PanePrograms.readsScreen`), so a native `claude` or
  `codex` costs nothing per screen. It passes the screens to
  `PanePrograms.observe`: the latest at most every 250 ms, each again once shown
  that long, and none once the watch ends. The desktop redraws on
  `PanePrograms`'s panes, so the chip and the keyboard's reader follow.
- **The keyboard (`TerminalGlDesktopView`):** the app gives a terminal its
  pane's plugin with the keys (`keyboard(enabled, modifiers, program)`), and the
  desktop reads the plugin where the watch and the adapter read the line. Keys
  and reading arrive together, so no terminal is read with another terminal's
  plugin.
  - `Line` gives its text as both strings that the model takes.
  - `Keys`, with Keyboard suggestions on, makes the editor the plain-keys one,
    as with suggestions off, while the reading says so, and restarts the
    keyboard only when that changes. A pager's redraw, tmux's mode over it, or
    the setting turned off and on restarts nothing. Another tile taking keys
    restarts the keyboard once, with the editor that its program needs.
  - `Generic` runs termlib's own reading unchanged.
- **Detection (`crates/tntmux-core/src/control/model/subscriptions.rs`):** a
  subscription beside the titles' carries `pane_current_command`, whether
  `pane_in_mode` is non-zero (it counts modes), and tmux's sanitized `pane_mode`
  name (such as `copy-mode` or `view-mode`) in the mode prefix when active. The
  command is read once. A substitution empties a name that has any character
  outside `[A-Za-z0-9._+-]` that the regular expression library can match, and
  `=32` cuts the name to 32 characters and drops control characters (tmux 3.2a
  to 3.8). So a process's name can't forge control-mode lines, even where the
  library leaves a name, or bytes that it can't read, as they were. The Rust
  control model checks the safe set again, and takes anything else as no
  command. Keep both guards. A dead pane (`remain-on-exit`) has no command,
  though tmux would name the one it started with (`pane_dead`). The subscription
  is dropped and restored with the others at dormancy. Like a pane's title, the
  value is pane state: `list-panes` gives it at each seed and structure refresh,
  the subscription gives each change, and snapshots carry it, since tmux reports
  a pane's program only when it changes. The FFI passes typed fields, and the
  controller reports each pane's command, mode, and title to its `PanePrograms`
  as each arrives. The subscription's name (`tntmux-pcmd`) sorts before the
  titles' (`tntmux-ptitle`), so a pane's command comes before its title in each
  tick
  ([Detection, overrides, and the title bar](#detection-overrides-and-the-title-bar)).
- **The Enter gap (`SessionClient::send_bytes`,
  `crates/tntmux-core/src/control/model/input.rs`):** for a pane whose plugin
  names a gap, a CR that follows a printable byte goes in its own `send-keys`,
  after a `run-shell -d <gap>` line. tmux waits there, on the server, holding
  that client's commands but not its output, so the network can't close the gap.
  Each is its own command, so a `run-shell` that failed would lose the wait,
  never the Enter. The core keeps each pane's last byte sent across calls, so a
  CR in a later call counts too. The controller asks its `PanePrograms` for the
  plugin of the pane that each key goes to as it sends that key, so a switch of
  pane can't leave a stale gap, and its keys carry the gap through `sendBytes`
  to the core. `run-shell -d` with no command succeeds and waits on tmux 3.2a to
  3.8
  ([Enter timing and wrapped input](program-reference.md#enter-timing-and-wrapped-input)).
  The local tmux test (`local_tmux::control_model_live`) writes the model's
  three commands in one burst. The version matrix
  (`harness_openssh::enter_gap_harness`) sends text and CR through the live core
  and measures both server dispatch and when the pane reads each byte. A busy
  pane can read queued bytes together. The three program responses in
  [Enter timing and wrapped input](program-reference.md#enter-timing-and-wrapped-input)
  were measured without added load.
- **tmux's passthrough:** a program in tmux wraps a sequence meant for the
  terminal outside as `ESC P tmux; … ESC \`. tmux passes it on to its clients
  only with `allow-passthrough` on, but a control client gets the pane's output
  as written, and the app is the terminal outside. So the core and the app both
  filter the envelopes out of a pane's output. Each filter unwraps an OSC 52
  copy, to which the
  [remote clipboard](behavior/terminal-input.md#remote-clipboard) rule applies,
  and drops anything else, as tmux drops it by default, so it's never drawn.
  - [The core's filter](../crates/tntmux-core/src/control/passthrough.rs) runs
    on each pane's live output, before the output enters the model or reaches
    the app. It streams a copy as it arrives. It abandons an envelope at an ESC
    that isn't followed by ESC or `\`, from a program stopped partway through
    one, and renders the output from there, so that output never vanishes. It
    discards a payload past tmux's 1 MiB limit, and cancels a copy that an
    abandoned or oversized envelope cuts short with CAN.
  - [The app's filter](../android/core/input/src/main/kotlin/com/tntmux/core/input/TmuxPassthrough.kt)
    runs again before emulation, on live output and on a snapshot's deltas. In
    the app, every byte that it sees has passed the core's filter first. It
    reads an envelope's body by tmux's rules (`input.c`): an ESC and any byte
    but `\` is that byte, and `ESC \` ends it. It buffers each envelope, drops
    one past tmux's default 1 MiB limit whole, and passes a copy on only when
    the envelope holds exactly one OSC 52, with only its printable characters.
    It gives up on an envelope that hasn't ended 30 s after it began, where tmux
    gives up after 5 s by its own clock, since a 1 MiB envelope arrives whole
    over a 35 KB/s link in 30 s. The replay test
    ([Test tiers](writing-program-plugins.md#test-tiers)) writes the raw
    recordings through this filter alone.
- **Copy (`TerminalGlSelection`):** `selectedRows()` gives the lines of the
  screen that a selection covers, as the same rows that a plugin reads
  (`TerminalSelectedRows`), with the cells that the selection covers in each.
  The desktop's Copy and Share take the pane's plugin's `copy` of them, or else
  termlib's own copy, which also copies a selection that reaches into the
  history, which the program no longer shows. OSC 52 copies follow the remote
  clipboard rule.
- **The title bar:** the chip (`DesktopChromePainter.chip`) shows the label, and
  the tile menu's "Program…" opens a radio dialog like the one for the title
  bar's color.
