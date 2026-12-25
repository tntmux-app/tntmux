# Writing and testing program plugins

This guide says how to add a program plugin: the steps, how to record the real
program's fixtures, and the shared helpers that a plugin builds on. It also
gives the test tiers that check the plugins.
[Program plugins](program-plugins.md) describes the contract that every plugin
keeps, and the [program reference](program-reference.md) gives each program's
evidence, each plugin's facts, and the limits.

## Adding a plugin

1. Add a plugin in [the programs module](../android/programs/). Use the
   [shared helpers](#shared-helpers) where they fit. A plugin that reads an
   input box supplies an `InputWrap`. Describe the command, title, or screen
   evidence that lasts across releases, as
   [Detection, overrides, and the title bar](program-plugins.md#detection-overrides-and-the-title-bar)
   explains, and cite the sources in the plugin. A plugin that can return `Keys`
   supplies neither title nor box evidence.
2. Register it in `Programs.all`. Set `requiresInputRecording` for a plugin that
   reads input or returns `Keys`; tmux's modes, which no recording captures,
   have tests of their own. Set `inputInBox` for a plugin that reads its own
   box. Both fields are for tests only
   ([The contract](program-plugins.md#the-contract)). Update the contract tables
   in `ProgramsContractTest` to cover the registry.
3. Record the relevant behavior in the real program, and add the fixtures to
   `android/programs/src/test/resources/programs/<id>/`. Test the bounds and
   generic fallbacks in `ProgramsContractTest` or `ProgramScreensTest`, and add
   the plugin's row to [The plugins](program-reference.md#the-plugins).
4. From the repository root, run `scripts/dev/test.py ProgramsContractTest
   ProgramReplayTest`. The replay checks recognition, the final screen and
   cursor, and the declared input or copy behavior, through the same terminal
   library that the app uses.

Shell integration helps every plugin: with OSC 133 on, the shell marks its own
prompt. fish 4 does it itself. For bash and zsh, the
[user guide's Programs page](user-guide-programs.md#shell-prompts) gives one
line each.

### Record a fixture

Use a disposable Docker container with tmux 3.4 or later and the program already
installed, at the version that you want to test. Run it with no outbound
network, host mounts, account credentials, or secrets. Use synthetic text and
files, and remove the container afterward. The recorder uses the existing
container and installs nothing.

List the named recipes, then record a view of less in a running container named
`fixture`. The recorder prepares the recipe's input file in the container.

```sh
python3 scripts/programs/record_fixture.py --list
python3 scripts/programs/record_fixture.py --container fixture --program less --scenario view \
  --width 40 --out /tmp/less-view-40.json
```

Each row from `--list` gives the program, scenario, and supported widths. The
pane is 24 rows high. The [recipes](../scripts/programs/recipes.py) define the
ready screen, input steps, and expectations for each program. For the Codex copy
recipe, configure the loopback provider to return the
[fixed answer](../scripts/programs/answer.md). The recorder waits for the answer
and the copy picker as it sends the keys.

To record a custom scenario, pass `--ready` with a regular expression for the
ready screen, `--expect` with the expected result, and the command to start
after `--`. For example, to open a file you prepared in the container, use
`--ready '\(END\)' --expect '{"input":null}' -- less /tmp/example.txt`. Pass
optional input steps as a JSON array to `--steps`. You can also supply a launch
command after `--` for a named recipe. By default the recorder probes the
executable with `--version`. If you use a wrapper, set `--version-command` to
the command that prints the underlying program's version in the container.

#### Fixture JSON

| Fields                                | Contents                                                                                                                                                                                                                                                     |
| ------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `schemaVersion`                       | Integer format version, currently `1`.                                                                                                                                                                                                                       |
| `programVersion`                      | Upstream release from the executable's banner, for example `9.0` for Vim (major and minor only).                                                                                                                                                             |
| `tmuxVersion`                         | Release printed by `tmux -V`, without the `tmux ` prefix, for example `3.2a`.                                                                                                                                                                                |
| `program`, `scenario`                 | Plugin ID or one of its command names (for example, `less` for `pager`), and the scenario name.                                                                                                                                                              |
| `width`, `height`, `command`, `title` | Pane dimensions in cells and the foreground command and title that tmux reports at the ready screen.                                                                                                                                                         |
| `steps`                               | Ordered input actions. Each object has one of `text` (one UTF-8 write), `paste` (a bracketed paste), or `keys` (a tmux key name or string). Only `keys` takes an optional positive integer `repeat`. A swipe sends one word per step with its leading space. |
| `expect`                              | `input` gives the text before the cursor or `null` for plain keys. With `"tail":true`, only its visible suffix must match. `copy` is the text copied from the selection. `clipboard` is the text the program's own copy sends.                               |
| `output`, `screen`, `cursor`          | Base64-encoded output bytes from the start of the program, the final rows from tmux capture-pane, and the zero-based cursor position `[column, row]`.                                                                                                        |

Recording and replay require both versions. The recorder takes the first release
word in the program banner. It starts with a digit, optionally prefixed by `v`,
and contains only ASCII letters, digits or `.()+_-`. The recorder drops the
leading `v` and any final period and keeps prerelease and build suffixes. For
example, `less 590` gives `590` and `NVIM v0.12.6` gives `0.12.6`.

Review the text fields and decoded output. Put the JSON under
`android/programs/src/test/resources/programs/<plugin-id>/` and run
`scripts/dev/test.py ProgramsContractTest ProgramReplayTest`. If the replayed
screen or cursor differs from tmux's capture, record the settled screen again.

### Reviewing a plugin change

In the PR, give the program's version, the tmux version, and the fixture and
test results. Explain which command, title, or screen evidence identifies the
program. Check that layouts the plugin doesn't recognize fall back to the
generic behavior, and that the fixture shows the claimed input or copy behavior.

## Shared helpers

Each helper is written once, for two or more plugins:

- **`BoxReader(wrap)`** reads the input box of Ink, ratatui, OpenTUI, and Bubble
  Tea programs (Claude Code, Codex, OpenCode, Gemini CLI, Copilot CLI, and
  Antigravity CLI) wherever its plugin finds the box, as a `BoxPlace`: the box's
  rows and the columns that its text takes. Such a program wraps its input
  itself, so its rows are hard rows to the terminal. Each plugin states how its
  program wraps as an `InputWrap`: a small model of the program's own algorithm
  (textwrap's for Codex, wrap-ansi's for Claude Code, its editor's for Copilot
  CLI, its text buffer's for Gemini CLI, OpenTUI's for OpenCode, and Bubble
  Tea's textarea for Antigravity CLI), which the recordings check against the
  real program ([Test tiers](#test-tiers)). `read(screen, place)` takes the
  box's rows down to the cursor's, at most 32 (`MAX_BOX_ROWS`), and reads the
  likeliest input that the model draws as those rows:
  - Each row's text follows the text of the row before it, joined by no space, a
    space, two spaces, or a line break, each less likely than the one before.
    The reading is the input whose joins are fewest and smallest, then smallest
    last, so a long word's pieces join with no space, and the space goes before
    the word.
  - A row is checked once the two rows after it are read, or where the input
    ends, since how a program wraps a row can depend on them. Gemini CLI moves a
    row's last word to the next row when the space after it doesn't fit.
  - Row by row, the reader keeps the likeliest reading so far that ends in each
    pair of joins, so a join that only a later row decides isn't lost. Where the
    plugin says that its program places a word longer than a row by the word's
    whole length (its wrap is a `WholeWords`, as Claude Code's is), the reader
    instead keeps one reading for each run of joins back to the row before the
    one where the last word starts, at least two joins, unless that word starts
    a line. So a join before a word several rows long isn't lost either. Where a
    wrap carries more than where a row starts (Claude Code's hidden space), the
    reader rarely misses the likeliest reading there.
  - The cursor's row must start where its text starts in the input, so the
    reading puts the cursor on it, and where the input ends there, the row must
    be drawn exactly up to the cursor.
  - The row below the cursor's, where the box continues, only decides between
    readings. The `BoxPlace` says whether the box continues there.
  - Widths are the screen's, so a wide character counts as two cells.
  - The reading starts after the input's last line break, since the keyboard's
    editor holds one line.
  - The cursor left of the box's text, or rows that no input draws, means
    `Generic`.
  - The reader keeps the last box it read with its reading, since a program
    redraws its spinner or timer while its box stays the same.

  Some screens are drawn by more than one input, and read as the likeliest
  ([Limits](program-reference.md#limits)).
- **`InputBox(prompt, indent, margin, wrap)`** is a box that Ink, ratatui, and
  Bubble Tea programs draw in the same place on every screen, found by its
  prompt. The box starts at the nearest row at or above the cursor's that starts
  with the prompt, with each row on the way indented and not blank, and its text
  runs from `indent` to `margin` short of the right edge. The box continues
  below the cursor's row where that row is indented and not blank, so its
  programs leave the row below their box blank or unindented: Codex leaves a
  blank row, and Claude Code draws its rule from column 0. With no such row
  above the cursor, the reading is `Generic`. A program whose box moves with the
  screen finds its own `BoxPlace`, as OpenCode's plugin does.
- **`EditorLines(goesOn, shows)`** describes how an editor (vim, Neovim, emacs,
  or nano) draws a file's lines, as two facts: where a row's line continues onto
  the next row other than where the terminal wrapped it (emacs's `\`), and which
  cells of a row show the line, without the marks that the editor draws at the
  row's edges. From them, it reads the input: the cursor's line, from the row
  where it starts up to the cursor, with nothing trimmed, so a `$ x` or `>
  quote` in a file stays whole. It also copies a selection: a line that
  continues joins unchanged, and every other row is a line with its trailing
  spaces trimmed, as the generic copy trims them.

## Test tiers

| Tier                  | Runs                                            | What                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| --------------------- | ----------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Recordings            | every PR (host tier)                            | Each real program's raw output (`tmux pipe-pane -O`), with what was typed, where the cursor ends, and the expected copy, written into the app's emulator through the app's passthrough filter (`ProgramReplay`, which `ProgramReplayTest` runs on the host libvterm). The test checks results, never bytes: the plugin recognizes the pane, and by each of its signals alone (its name, its title, and its box); under a name that no plugin claims, with a fresh title and with a stale one; and under a shell's name. No other plugin's title or box matches it. The screen is tmux's; `input()` gives what was typed, or `Keys` where nothing is edited (a pager, or Neovim's normal mode); `copy()` gives the text that the rows show (the original, where the program shows all of it); and a program's own copy of an answer reaches the clipboard whole. |
| Detection             | every PR (plain JVM)                            | `ProgramsContractTest`: each recording's command and title; the names and titles of each program's other installs and hosts, including macOS's names; lookalike titles and names that give none; and no name or title that two plugins share. `PaneProgramsTest`: a pane's plugin over a run of reports and screens in tmux's order: a stale title, a program run again, a seed's report, a box that sticks and each way that it ends, a shell under another program's box, and a dead pane.                                                                                                                                                                                                                                                                                                                                                                    |
| Helpers               | every PR (plain JVM)                            | `InputBox` and the other helpers, on a fake `TerminalScreenView` whose screens are drawn as each program draws them (`ProgramScreensTest`): a wrap at a space, a word longer than the box, an insertion row, a hidden space, the program's breaks without a space, wide characters, the screens that more than one input draws, a box taller than the reader reads, and no box; and an editor's lines, wrapped, continued, or scrolled: the helpers read and copy them without their marks.                                                                                                                                                                                                                                                                                                                                                                     |
| The keyboard          | every PR (plain JVM)                            | `KeyboardSimulation` with fake framed programs (`FramedScreen`, which draws each `InputBox` program's box with its own model, wide characters on two cells, so each check also proves that the plugin's reading draws the box; see [Limits](program-reference.md#limits)): across a wrap, the plugin's line keeps the keyboard's words, and nothing rewrites the editor. The negative matrix and the random sequences run on it too. Fake editors (`EditorScreen`) check that swipes across vim's and emacs's wraps and nano's scroll restart nothing. A box taller than its reading restarts nothing either.                                                                                                                                                                                                                                                   |
| The plain-keys editor | every PR (host tier)                            | On the desktop (`DesktopKeyboardTest`), the editor's kind as each reading changes, and the keyboard's restarts counted after the watch's longest wait: one for each change of kind (a pager, a shell, Neovim's modes, or another tile taking keys), and none for a redraw, tmux's mode over a pager, Keyboard suggestions turned off and on, or Neovim's operator-pending mode after its normal mode.                                                                                                                                                                                                                                                                                                                                                                                                                                                           |
| The core              | every PR (Rust); nightly on every harness build | The subscription's format, its dormancy, and the Enter gap's commands and dispatch floor under load; a dead pane's empty command, and a pane's command reported before its title: each on the local tmux, and on tmux 3.2a to 3.8.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |

The pinned live Gboard run (`gboard-live.yml`, bash and vi) exercises the
Android keyboard.

## Recording environment

Record the real program in a disposable, offline container. The procedure in
[Record a fixture](#record-a-fixture) uses Docker, a container that you
provision, and the repository's test tools.

A Codex case that only reads the input needs no answer: type a synthetic prompt,
and leave it unsubmitted. A copy case needs an answer. In the disposable
container, run a loopback HTTP test server that returns fixed, synthetic
Markdown from `POST /v1/responses` as server-sent events. For Codex 0.167.0, the
stream can send `response.created`, an assistant message with `output_text` in
`response.output_item.done`, and `response.completed`. Select that provider in
the container's Codex config:

```toml
model = "fixture"
model_provider = "fixture"

[model_providers.fixture]
name = "Fixture"
base_url = "http://127.0.0.1:8765/v1"
wire_api = "responses"
```

Log in with a dummy API key in the container. The `copy` recipe submits the
synthetic prompt and copies the answer through the `/copy` picker. It expects
the server to return [`answer.md`](../scripts/programs/answer.md).
