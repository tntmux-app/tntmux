# Program reference: evidence, plugins, and limits

This reference gives the measurements of each program that its plugin relies on,
the standards that the plugins use, each plugin's facts, and the limits of what
the plugins read. [Program plugins](program-plugins.md) describes the contract
that the plugins keep, and
[Writing and testing program plugins](writing-program-plugins.md) describes how
to add one.

## Evidence

This evidence is a snapshot, not kept current. The measurements in this section
used Gboard `18.4.1.985164140` on a Pixel 5, and tmux 3.6 in a recording
container like the one that
[Recording environment](writing-program-plugins.md#recording-environment)
describes. The measurements of `run-shell -d` covered the tmux versions that
they list.

### Enter timing and wrapped input

**Enter becomes a newline in Codex 0.167.0.**

| What reaches Codex                                                                                  | Result                                                               |
| --------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------- |
| a word and CR in one `send-keys`                                                                    | not submitted (1 of 1)                                               |
| a word, then CR, in one command list with nothing between                                           | not submitted (2 of 2)                                               |
| a word and CR as two `send-keys` lines that tmux reads together                                     | not submitted (3 of 3)                                               |
| a word, then CR 20 ms to 300 ms later, the wait kept by tmux                                        | submitted (10 of 10)                                                 |
| two lines read together, with `run-shell -d 0.03` or `0.05` between them                            | submitted (6 of 6); accented text with 0.03 s to 0.13 s too (6 of 6) |
| the phone, a swipe then Enter (3 traces) or a typed word, a space and Enter (1), over a normal link | submitted, in each                                                   |
| the phone, a swipe then Enter, over a link that holds data and delivers it in bursts                | a newline, not submitted                                             |

- **Cause:** Codex treats a character that arrives within its paste-burst window
  as part of a paste, and suppresses CR submission within
  `PASTE_ENTER_SUPPRESS_WINDOW` (120 ms from Codex 0.174.0;
  `codex-rs/tui/src/bottom_pane/paste_burst.rs`). The app sends the word and the
  Enter separately, but a stalled mobile link or Wi-Fi's power saving can
  deliver them together. tmux then runs both commands at once, and Codex reads
  them in one read.
- **Fix:** A gap kept on the phone isn't enough, since the network can remove
  it. tmux has to keep the gap on the server, as `run-shell -d` does. On each of
  the harness's tmux builds (3.2a, 3.3a, 3.4, 3.5a, 3.6, and 3.8), `run-shell -d
  0.05` succeeds and the server dispatches CR at least 45 ms after the last text
  byte. The harness checks 20 samples per version with the server idle and 20
  with a busy worker on the same CPU. It checks the pane's byte order and
  reports the time between reads. On unloaded tmux 3.6, one write delivered the
  text, each program's wait, and the CR to a control client. On Codex 0.177.3,
  `0.05` through `0.13` s fail to submit, `0.15` s submits intermittently (8 of
  10), and `0.175` s and `0.20` s submit every time (10 of 10 each), so Codex
  uses a 200 ms gap. Gemini CLI 0.71.1 started its request and signed-out
  Copilot CLI 1.0.125 refused the submitted prompt with a 50 ms gap.

**Unrelated suggestions after a wrap in both Codex and Claude Code.**

- With a wrapped line in Codex's box, the editor held `  field until`: the
  continuation row and its indentation, not the line.
- One second after the echo of a swipe that wraps onto a new row, the editor's
  text changed from the whole line to `  hello`, that row alone. Gboard's
  suggestions follow the editor's text.

**A swipe cancelled after a wrap.** The editor's text is replaced one second
after a wrapping swipe's echo. Over a slow link, with or without a wrap, an echo
later than that second restarts the keyboard then: one second after a word whose
echo the stalled link held. A person who swipes word after word is often
mid-gesture a second after the last echo, and an editor rewritten or restarted
under a gesture is the likely reason that Gboard drops the gesture. The scripted
swipes are 3 s apart, so the traces show the restart but don't capture the
cancellation itself.

**The prompt glyph is in the editor:** `› ` in Codex, and `❯` with its no-break
space in Claude Code, so the keyboard's delete gesture can reach them.

### The programs, offline

The versions measured reach their input with no account and no network
connection:

| Program           | Version            | What it takes                                                                                                                                                                                                                                                                    |
| ----------------- | ------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| bash, zsh, fish   | 5.2.15, 5.9, 4.9.3 | nothing                                                                                                                                                                                                                                                                          |
| vim, Neovim       | 9.0, 0.12.6        | nothing                                                                                                                                                                                                                                                                          |
| emacs, nano, less | 28.2, 7.2, 590     | nothing                                                                                                                                                                                                                                                                          |
| Claude Code       | 2.1.319            | a seeded `~/.claude.json` (onboarding done, the folder trusted, a dummy key approved) and the dummy key                                                                                                                                                                          |
| Codex             | 0.177.3            | `codex login --with-api-key` with a dummy key, the folder trusted, and update checks off; for a case that submits a prompt, a provider that points at a loopback server that streams a canned answer ([Recording environment](writing-program-plugins.md#recording-environment)) |
| OpenCode          | 2.6.4              | nothing                                                                                                                                                                                                                                                                          |
| Gemini CLI        | 0.67.0             | the folder trusted, API-key authentication selected, and a dummy key                                                                                                                                                                                                             |
| Copilot CLI       | 1.0.125            | the folder trusted; it asks for `/login` but takes typing                                                                                                                                                                                                                        |
| Antigravity CLI   | 1.5.29             | seeded `~/.gemini/antigravity-cli/settings.json` (`modelProvider: "gemini"`, the folder trusted) and `cache/onboarding.json`, and a dummy `GEMINI_API_KEY`                                                                                                                       |

### Codex's own copy

Measured with Codex 0.167.0 answering from a loopback Responses test server
([Recording environment](writing-program-plugins.md#recording-environment)),
with tmux 3.2a to 3.8:

- **Codex copies an answer exactly by itself.** `/copy` opens a picker whose
  first row sends the whole answer's Markdown source.
- **Inside tmux, the copy reaches the app as OSC 52 in tmux's passthrough.**
  Codex first asks tmux to set the clipboard of the session's most recently
  active client (`load-buffer -w`), which needs that client's `Ms` capability.
  The app's control client has no capabilities at all (`show-messages -T` lists
  none), so Codex writes the OSC 52 itself, wrapped for tmux: `ESC P tmux; <the
  OSC 52, each ESC doubled> ESC \`.
- **libvterm can't read that envelope.** Inside a control string, an ESC that
  isn't followed by `\` cancels the string. The app filters the envelope out
  before emulation, so libvterm receives the OSC 52 copy
  ([Where it plugs in](program-plugins.md#where-it-plugs-in)).
- **Which copy to use:** Codex's `/copy` keeps the whole answer, so its plugin
  adds no copy from the screen. A selection's copy in the AI coding agents is
  the generic copy. A plugin copies a selection only for the editors, whose
  lines it joins as the editor marks them ([The plugins](#the-plugins)).

## Standards used

- **tmux formats, through control-mode subscriptions** (`refresh-client -B`, as
  for `pane_title`): `pane_current_command`, `pane_in_mode`, and `pane_dead` say
  what runs in a pane, without polling
  ([Detection, overrides, and the title bar](program-plugins.md#detection-overrides-and-the-title-bar)).
- **OSC 133 semantic prompts** stay the first source for shells. fish 4 emits
  them itself. For bash and zsh, the
  [user guide's Programs page](user-guide-programs.md#shell-prompts) gives a
  line that marks the prompt.
- **OSC 0 and 2 titles,** through tmux's `pane_title`, where the command doesn't
  name the program (`node`, a version number, or `ssh`). Only a title set after
  the command started counts.
- **DECSCUSR cursor shapes:** Neovim's bar cursor marks insert mode.
- **Bracketed paste (mode 2004).**
- **OSC 52** is the exact copy where a program offers one, and a plugin's copy
  from the screen is the fallback. Measured in tmux 3.6 with Neovim 0.12.6, Vim
  9.0, and emacs 28.2:
  - Codex's `/copy` sends one through tmux's passthrough
    ([Codex's own copy](#codexs-own-copy)).
  - Neovim's `"+y` sends one only with its OSC 52 provider set
    (`vim.g.clipboard = 'osc52'`, from 0.11). Otherwise it copies into tmux's
    buffers. With the provider set, `"+p` sends an OSC 52 query for the
    clipboard, which the app ignores
    ([Remote clipboard](behavior/terminal-input.md#remote-clipboard)).
  - emacs sends one as it copies or cuts text, only with `setSelection` among
    its tmux capabilities (`xterm-tmux-extra-capabilities`, from `term/tmux.el`,
    which replaces `xterm-extra-capabilities` there). Emacs loads that file
    where `TERM` is tmux's own. A `screen` TERM loads `term/screen.el`, which
    wasn't measured.
  - Vim 9.0 has no OSC 52 copy.
  - tmux's copy mode tells a control client only that a buffer changed
    (`%paste-buffer-changed`), never what was copied.

  The [user guide](user-guide-programs.md#a-programs-own-copy) says how to turn
  on Neovim's and emacs's OSC 52 copy.
- **No standard describes a program's input box or how it wraps,** which is the
  gap that plugins fill.
- **Kitty's keyboard protocol** would let a program tell Shift+Enter from Enter,
  but termlib and libvterm don't speak it.

## The plugins

| Plugin          | Detects                                                                                                                                                                                                                   | Input                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              | Enter gap                                                                                                      | Copy                                                                   |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------- |
| bash, zsh, fish | the command, unless another plugin's box is on the screen ([Detection, overrides, and the title bar](program-plugins.md#detection-overrides-and-the-title-bar))                                                           | `Generic`: OSC 133's marks, else a common prompt ending                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            | —                                                                                                              | generic                                                                |
| vim and Neovim  | `vi`, `vim`, `view`, `vimdiff`; `nvim`                                                                                                                                                                                    | Neovim's terminal (`-- TERMINAL --` starting the last row): `Generic`, since what runs there takes text; insert mode, where it's certain (`-- INSERT --` starting the last row, or in Neovim, which sets its cursor for each mode, a bar cursor): `EditorLines`, a line continuing where the terminal wrapped it, as both have it do by writing past a row's end; in Neovim, any other cursor it sets (a block or an underline: normal, visual, command-line, operator-pending, and replace mode): `Keys`; the terminal's own cursor, and vim's other modes: `Generic`                                                                                                                                                                                                             | —                                                                                                              | `EditorLines`: the rows the terminal wrapped joined, their spaces kept |
| emacs           | `emacs`, `emacs-nox`, `emacsclient`; `emacs-<version>` and `Emacs`, Homebrew's builds on macOS                                                                                                                            | `EditorLines`, a line continuing from a row that ends in `\` in its last column, the glyph dropped                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                 | —                                                                                                              | the same                                                               |
| nano            | `nano` (macOS's `nano` is UW pico, a different editor)                                                                                                                                                                    | `EditorLines`, the cursor's row, a line too long for the screen cut at its edge with `<` (start out of view) and `>` (end out of view) in reverse video, the marks dropped                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         | —                                                                                                              | the same                                                               |
| Pagers          | `less`, `man`, `more`                                                                                                                                                                                                     | `Keys`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | —                                                                                                              | generic                                                                |
| tmux's modes    | `pane_in_mode`                                                                                                                                                                                                            | `Keys`                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | —                                                                                                              | generic                                                                |
| Codex           | `codex`, and `codex-<target>` (Homebrew's older cask on macOS); its box with its header (`>_ OpenAI Codex`) above, or, under a name no plugin claims, its box alone with a blank row under it. Its titles name no program | `InputBox("› ", 2, 1)`, wrapped as textwrap does: at spaces, after a hyphen, a slash, a dash, or an ideographic space, before an em dash, beside CJK and emoji, never before closing punctuation or a small kana; a long word moved to a row of its own                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            | 200 ms ([Enter timing and wrapped input](#enter-timing-and-wrapped-input))                                     | its own `/copy`, as OSC 52 ([Codex's own copy](#codexs-own-copy))      |
| Claude Code     | `claude`; a title starting with `✳`, `◐`, or `◑` and a space; its box between `─` rules. On macOS, its installer's file is named for its version (`2.1.322`), and npm's is `claude.exe`                                   | `InputBox("❯ ", 2, 2)`, wrapped as wrap-ansi does: at spaces only, a long word broken where it starts unless a row of its own saves one, a space after a full row hidden at the next one's start, a line's first row keeping its leading spaces                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                    | none: a swipe then Enter submits                                                                               | generic ([Codex's own copy](#codexs-own-copy))                         |
| Gemini CLI      | `gemini`; a title starting with `Gemini CLI (`, `Gemini - `, or a status glyph (`◇`, `⏲`, `✋`, or `✦`) and two spaces; its box between rows of `▄` and `▀`                                                               | `InputBox(" > ", 3, 3)`, wrapped as its text buffer does: first fit at spaces only, the break space fitting too, one space dropped after each row, a long word cut where a row is full                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             | 50 ms: a CR within 30 ms of a typed character is a newline (`FAST_RETURN_TIMEOUT`)                             | generic ([Codex's own copy](#codexs-own-copy))                         |
| Copilot CLI     | `copilot`; a title ending with `GitHub Copilot`, after the session's title; its rail, or its plain box between `─` rules                                                                                                  | its own rail box where it knows the terminal's background, as in a tile on tmux 3.4 or later (`╻`, `┃`, and `╹` down column 0 beside the box's edges and rows, its text from column 2 to 1 short of the right edge), else `InputBox("❯ ", 2, 3)`; both wrapped as its editor does (the `cli-main.js` its binary carries): each line with a space after it for the cursor, a space at a full row's end hanging on that row, a full row followed by the cursor moving the cursor to an empty row, and otherwise breaking after the last space or tab when the crossing word fits a row or takes fewer rows when moved there                                                                                                                                                          | 50 ms: 32 or more characters in one read are a paste, where a CR doesn't submit (a trailing one is dropped)    | generic ([Codex's own copy](#codexs-own-copy))                         |
| OpenCode        | `opencode`, `opencode2` (`@opencode/cli`); the title `OpenCode`, or one starting with `OC \| `; its box, its bar with no `╻` above it (Copilot CLI's rail has one)                                                        | its own `BoxPlace`, since its box moves with the screen (centered on the home screen, beside the sidebar on a wide one): the bar `┃` left of the cursor's text and on every row down to the box's bottom edge `╹▀▀▀`, whose length gives the width (1-cell horizontal padding below 44 columns and 2-cell otherwise, read from the footer row above `╹`), and the rows with text around the cursor's. Wrapped as OpenTUI 0.9.18 does: at whitespace (dropping wrapped separators while preserving logical-line indentation), punctuation (`-/\.,;:!?`, brackets, hyphens, and CJK punctuation) unless followed by closing punctuation, ASCII/CJK script transitions, and between adjacent CJK characters; a word longer than a row moves to its own row and cuts by whole clusters | none: OpenTUI takes only a bracketed paste for a paste, and each other character for a key (`stdin-parser.ts`) | generic ([Codex's own copy](#codexs-own-copy))                         |
| Antigravity CLI | `agy`; its box between `─` rules. Its titles name no program                                                                                                                                                              | `InputBox("> ", 2, 1)`, wrapped as its Bubble Tea textarea does: at Unicode spaces (`' '`, `'\t'`, and ideographic spaces), spaces staying while they fit and overflowing onto the next row, a non-space word that overflows a non-empty row starting on its own row and broken to fill rows when wider than the box                                                                                                                                                                                                                                                                                                                                                                                                                                                               | none: a burst of text and CR submits                                                                           | generic ([Codex's own copy](#codexs-own-copy))                         |

Each plugin's KDoc describes the facts that it uses, cites their sources, and
names the program version that its recordings show, where they show one.

## Limits

- **A plugin reads the screen, so a redraw that it doesn't know reads as no
  box,** and the generic behavior runs. To reproduce one in the replay test,
  record the changed redraw.
- **Gemini CLI 0.71.1 shows its input box before authentication finishes.** Text
  sent with Enter during that interval can stay in the box. After the
  authentication banner appears, the same input starts a request.
- **Where no plugin reads the line, a program that wraps its own input gets the
  generic behavior at each wrap.** That covers a program with no plugin or with
  its plugin turned off, an `InputBox` taller than the pane with its prompt row
  scrolled off (Claude Code's or Copilot CLI's), a blank row, and an editor's
  wrap that it doesn't mark, as described below. The cursor's row alone isn't
  the line's end as typed, since the space before its word is left on the row
  above. So the editor is emptied and the keyboard restarts, which can cancel a
  swipe under way, and the editor then holds the cursor's row
  ([Enter timing and wrapped input](#enter-timing-and-wrapped-input)).
- **A reading of only the line's end:** a box taller than 32 rows, Codex's and
  Gemini CLI's boxes scrolled past their first row, or nano's line scrolled
  sideways. The model takes a tail of the editor's text as last echoed, then the
  words since, as their echo ([Rules](program-plugins.md#rules)), so typing
  there doesn't restart the keyboard. On a slow link, an echo that has shown
  only some of the words since does restart it: the model keeps a partial echo
  only while the whole held line shows.
- **An editor's line reads as far as the editor marks it:**
  - Neovim has the terminal wrap a row only where it draws the row's last cell,
    so a wrap after a space that it left blank isn't marked, and neither are the
    rows of a file that it has only now opened. Its reading starts at the next
    row there, where the keyboard restarts once, as on any line without its
    words, and a copy breaks the line there. Its own `"+y` copies exactly with
    its OSC 52 provider set ([Standards used](#standards-used)).
  - nano's `softwrap` (off by default) draws a long line on several rows without
    marking them, so the reading starts at the cursor's row, as at any wrap that
    no plugin reads.
  - A number or sign column (vim's `number`), a window split beside the
    cursor's, or the editor's own prompt (emacs's minibuffer, or nano's) reads
    as part of the line. So does what fills a row's end where a wide character
    doesn't fit (vim's `>`, or emacs's blank cell).
- **An editor's mode is read only where it's certain.** vim's cursor may be the
  one that the shell left (vim sets none unless its `t_SI` and `t_EI` are set),
  so its normal mode is generic: the full editor, with a swipe typing a word of
  commands. A Neovim configuration that draws insert mode with a steady block
  and hides `-- INSERT --` (`noshowmode`) reads as normal mode, with plain keys.
  Neovim's command line and replace mode take plain keys too, since their
  cursors are a block and an underline. Escape on the extra keys after typing in
  insert mode restarts the keyboard twice, about a round trip apart: once as an
  extra key ends the keyboard's composition, as any extra key does, and again as
  Neovim's normal mode makes the editor the plain one.
- **Some screens are drawn by more than one input.** A program that wraps its
  own input draws the same rows for some inputs, so its plugin reads the
  likeliest input that draws them
  ([Shared helpers](writing-program-plugins.md#shared-helpers)), the same way
  each time:
  - More spaces at a wrap read as fewer, and a line break reads as a space where
    either draws the same rows.
  - No space reads where one could be: a long word's pieces, a break after a
    hyphen or beside CJK, or the space that Gemini CLI drops after a word
    exactly a row wide.
  - Where a space could go before a long word or into it, the space goes before
    it.
  - Three or more spaces at a row's end, where fewer wouldn't wrap, read as a
    line break, so the reading starts after them.
  - When Codex or Copilot CLI draws a cursor at the start of the next row
    immediately before the spaces that a full row's wrap hangs, it reads as
    after those spaces.
  - In Gemini CLI, a cursor that starts a row showing nothing reads as after a
    line break, with the input ending at the cursor, though spaces after it that
    the box doesn't draw can put it there. After a row a space short of full, a
    typed space and one after the cursor end the row before the first space,
    which Gemini CLI drops.
  - A box scrolled past its first row reads from its top row, where Codex and
    Gemini CLI (past 10 rows) draw their prompt again. A box taller than 32 rows
    reads from the thirty-second row up, as though the input started there. Text
    above can decide how the program draws those rows, so there the reading's
    spaces can differ from what was typed: Claude Code and Copilot CLI place a
    long word by its whole length, and Claude Code gives a space after a full
    row the next row's first cell, undrawn. Likewise, a reader inspects at most
    one row below the cursor, so in Claude Code, Copilot CLI, and OpenCode, when
    the cursor sits inside or above a long word that continues past that row,
    the unseen tail below can decide how the word wrapped and the reading's
    spaces can draw only the rows read.

  `FramedScreen` checks that each reading draws the box after the line as typed,
  up to where a reading can start: the line's start, a line break, a row after
  three or more spaces, the cursor's row where only the spaces after the cursor
  on its line start the reading there, or the top row read. In a box taller than
  32 rows, it checks that the reading draws the box from the top row read, as
  though the input started there; where a `WholeWords` word continues past the
  row below the cursor, it also accepts a reading that draws the rows read
  through that row. Where the reading drops a space that the keyboard typed, the
  keyboard restarts once, as on any line without its words, and then holds the
  reading. If the reading still ends with the line that the keyboard holds and
  the start of its words (a word typed twice, say), it looks like their echo
  under way, so the keyboard keeps them until the line changes.
- **Where a model leaves out the program's rules, a wrap there reads with a
  space.** Codex's model leaves out Unicode's rarer breaks: after `?`, `!`, `}`,
  or `|` before a letter (a space follows those far more often, so a URL's query
  wrapped after its `?` reads with one), around a hyphen, `%`, `$`, or curly
  quotes beside CJK, and between full-width Latin letters. The recordings check
  the rest.
- **A blank row in an `InputBox` reads as no box,** so the generic behavior runs
  until the input changes. That covers a blank line typed or pasted into Codex's
  box. In Claude Code, it also covers a full row followed by a word exactly a
  row wide, which leaves a blank row where the carried space was. In Copilot
  CLI's plain box, it also covers a full row followed by two spaces and a word
  that moves onto the next row, leaving the second space alone on a blank row.
  Copilot CLI's rail box marks every row, blank ones too, so the plugin reads
  them. During that generic fallback, the editor can still hold a longer suffix
  of the typed line when an active composition straddles the wrap onto the
  cursor's row or when unconfirmed text's prefix matches the cursor row's tail,
  so `FramedScreen.showsToo` accepts those cases when an intermediate blank row
  is present.
- **Copilot CLI's rail box draws no prompt,** so its shell mode (`!`) reads as
  the box's text there, and as no box in the plain box. With its sessions
  sidebar open (closed by default, at 53 columns or more), its box moves right
  of the sidebar and reads as no box.
- **In Claude Code, two splits of a long word's tail can tie:** in a URL's tail
  that falls a cell short of a full row, followed by a word at least as long as
  the URL's prefix before the break, with the cursor moved back into it. Then a
  space can read into the URL, and none before the next word.
- **Some programs show a paste as a placeholder,** which reads as that text,
  though one backspace deletes it: Codex for a paste of over 1,000 characters
  (`[Pasted Content N chars]`), Gemini CLI for one of over 5 lines (`[Pasted
  Text: N lines]`) or 500 characters (`[Pasted Text: N chars]`), and OpenCode
  for one of 3 lines or more, or over 150 characters (`[Pasted ~N lines]`).
  Gemini CLI shows an image's `@` path, typed or pasted, as `[Image …]` once the
  cursor leaves it, and OpenCode shows a pasted file's path as a placeholder.
- **Gemini CLI's other prompts read as no box:** its shell mode (`!`) and YOLO
  mode (`*`). With its `ui.terminalBuffer` or `ui.useAlternateBuffer` setting on
  (both off by default), its box is a cell narrower than its plugin's, and
  wrapped rows misread. To diagnose it, record that configuration and replay it.
- **A theme whose background is transparent draws no bottom edge** under
  OpenCode's box, so the box reads as none.
- **Some programs aren't recognized,** where what would show them could take
  another program's text for plain keys, or where nothing shows them:
  - an editor or pager under another name: `sudo vim`, `git commit`'s editor,
    `git log`'s less, and macOS's `man`, a script that tmux names by its shell;
  - Codex under a shell once its header has scrolled away; Codex under any name
    that it doesn't claim while a dialog or picker covers its box; and any
    program there while a dialog covers its box and the title isn't its own;
  - a pane that isn't taking keys, whose screen isn't read: only its name and
    title count, and a box that it showed while it took keys counts while its
    title is its program's;
  - any program while Recognize programs is off.

  "Program…" picks any of them.
- **A pager's name covers what it runs:** less's `v` runs an editor and `!` a
  shell under less's own name, so they take plain keys until they end. Reading
  the pager's prompt instead would read every redraw that moves the cursor off
  it, and less's own prompts that aren't in reverse video (`:5`, `set mark: `),
  as text, and restart the keyboard there. Off in "Program…" gives them the full
  keyboard.
- **Some programs are taken for another:** a fork or lookalike that draws a
  program's box or sets its title, a `› ` prompt under `ssh` (Codex's box,
  unframed), and a program that a shell's script ran and that crashed, while its
  title stays. Off in "Program…" turns that off, and none of them gets plain
  keys.
- **A crash leaves the program's title,** which tmux keeps until something sets
  another. The next command makes it stale, but the same program run again,
  setting the same title, which tmux doesn't report again, is recognized only
  once its box shows. And tmux reports nothing while the app is away from the
  session (dormant, or reconnecting), so a command that changed and changed back
  meanwhile reads as the same run, with its title as fresh as it was.
- **A reconnect's reseed** loses the terminal's own wraps and OSC 133's marks,
  until the program redraws or the shell prints its next prompt. A plugin that
  reads the program's box keeps working.
- **A program's own copy in tmux goes to the session's most recently active
  client** (Codex's `/copy`, for one). tmux records a control client's activity
  only when it attaches, so with a terminal also attached, and typed into since
  the phone attached, the copy goes to that terminal instead.
- **Copy reads the screen,** so it can't restore what a program clipped from
  view. OSC 52 can, where the program offers it.
