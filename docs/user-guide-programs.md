# Programs

This part of the [user guide](user-guide.md) explains how TNTmux recognizes the
program in a pane, and how that changes the keyboard and copy. It also says how
to set up your shell's prompt and a program's own copy.

## Recognized programs

The title chip names the program in the pane that takes keys, when TNTmux
recognizes it: bash, zsh, fish, Vim, Neovim, Emacs, nano, a pager (less, man, or
more), one of tmux's modes, Claude Code, Codex, Gemini CLI, Copilot CLI,
OpenCode, or Antigravity CLI.

With **Keyboard suggestions** on, a recognized program changes the keyboard:

- **The keyboard sees the program's own input**, such as an AI coding agent's
  input box or an editor's line, across its wraps, without Emacs's `\` or nano's
  `<` and `>`. So suggestions follow what you typed, and a swipe isn't canceled
  where the line wraps.
- **Plain keys where nothing is edited.** In a pager, in tmux's modes, and in
  Neovim outside insert mode, the keyboard gives plain keys, with no suggestions
  or swiping, so each key goes as a command. Vim's mode isn't certain, so in
  Vim's normal mode the keyboard stays full.
- **Enter after a swipe submits** in Codex, Gemini CLI, and Copilot CLI.

**Copy** from an editor joins a line that the editor wrapped, without the
editor's marks. [Program plugins](program-plugins.md) explains how recognition
works.

## Choose the program

**Program…** in the tile menu chooses the program for the pane that takes keys.
Choose **Automatic**, which shows what was recognized, **Off**, or any program.
The choice holds while the pane runs the same command.

An AI coding agent is recognized by its input box, even over `ssh` or `mosh`, in
a container, or through `npx`. Another program started that way isn't. Choose it
in **Program…**, and choose **Automatic** again when you leave it.

**Settings** › **Keyboard** › **Recognize programs**, on by default, turns
recognition off in every tile.

## tmux modes

When a pane enters one of tmux's own modes (such as copy mode, view mode, or
choose-tree—for example, from scrolling in another attached terminal), tmux
intercepts your keys instead of sending them to your program (and with
`automatic-rename` on, renames the window to `[tmux]`). tmux control mode
doesn't display these mode screens, so the underlying program remains frozen on
screen.

While a pane is in a tmux mode, TNTmux shows a prominent banner at the top of
the tile naming the active mode with an **Exit tmux mode** button (even when
**Recognize programs** is off). You can also run **Exit tmux mode** from the
tile menu, the **Program…** dialog, or the Command Palette. TNTmux never exits a
tmux mode passively, so another client attached to the same session isn't
interrupted.

## Shell prompts

The keyboard sees only the command after the prompt. A shell that marks its
prompt with OSC 133 shows exactly where the command starts. fish 4 marks its
prompt itself.

For bash, end `~/.bashrc` with this line, after anything else that sets the
prompt:

```bash
PS1='\[\e]133;A\a\]'"$PS1"'\[\e]133;B\a\]'
```

For zsh, end `~/.zshrc` with this line:

```zsh
PROMPT=$'%{\e]133;A\a%}'"$PROMPT"$'%{\e]133;B\a%}'
```

A prompt that's rebuilt before each command, such as Starship's in bash or
powerlevel10k's, loses the marks after the first prompt.

Without the marks, the keyboard looks for a common prompt ending: `$`, `#`, `%`,
`>`, or `❯`, followed by a space. For a prompt that ends otherwise, such as a
theme's `➜  ~ `, the keyboard sees the whole row, prompt included.

## A program's own copy

A program in the focused pane that copies with OSC 52 puts exactly what it
copied on the phone's clipboard, including a long line whole. Inside tmux,
programs differ:

- **Codex:** its `/copy` reaches the phone, unless another terminal attached to
  the session has been typed into since the phone attached. Then that terminal
  gets the copy.
- **Neovim** copies into tmux's buffers instead. To make `"+y` copy with OSC 52
  in Neovim 0.11 or later, add `vim.g.clipboard = 'osc52'` to `init.lua`. Then
  paste with **Paste**: `"+p` (and `p` with `clipboard=unnamedplus`) asks the
  terminal for its clipboard, which TNTmux never answers, so Neovim waits about
  10 seconds and pastes nothing.
- **Emacs** sends each cut or copy to the phone with OSC 52 after its init file
  has `(setq xterm-tmux-extra-capabilities '(modifyOtherKeys setSelection))`.
  This works where the pane's `TERM` is tmux's own: `tmux-256color`, its default
  since tmux 3.3.
- **Vim 9.0**, Debian 12's, has no OSC 52 copy, and **tmux's copy mode** copies
  into tmux's buffers. Copy with a selection instead.
