#!/usr/bin/env python3
"""Deterministic terminal workloads for the benchmark suite.

See docs/benchmarking.md, "Workloads".

Usage:
  gen.py run KIND [--seed N] [--lps N] [--bps N] [--seconds S]
  gen.py session [--session NAME] ensure
  gen.py session [--session NAME] run SLOT KIND [RUN OPTIONS]
  gen.py kinds

Every workload is a pure function of its kind, seed, size and tick: frames() yields
the bytes for each 20 ms tick, so the same arguments always produce the same bytes.
The generator's own PRNG keeps that true across Python versions. `run` writes them
with the tty's output processing off, so exactly these bytes reach tmux. It paces
the ticks on the monotonic clock, catches up after a stall, and starts again at the
new size when the terminal is resized. Each run first resets what a previous
workload in the pane may have left: the alternate screen, scroll region,
attributes and cursor.

`session ensure` adopts tmux session "perf", or --session's, (or creates it) with five windows named
w0..w4, whatever the base index, and keeps them when a workload exits; windows
already named for a slot keep it. Workloads assume a pane of at least 40x10. `session
run` replaces a slot's workload with `respawn-pane -k`, which keeps the window and
pane ids that the phone's tiles are pinned to. loads.sh recreates the session,
which discards those ids.
"""

import argparse
import contextlib
import hashlib
import io
import os
import shlex
import signal
import subprocess
import sys
import time

TICK = 0.02
TICKS_PER_SECOND = 50
SESSION = "perf"
SLOTS = 5

ESC = "\x1b"
CSI = ESC + "["
RESET = CSI + "m"
ALT_ON = CSI + "?1049h" + CSI + "H" + CSI + "2J"
HIDE_CURSOR = CSI + "?25l"
# What any earlier workload in the pane may have left behind.
START = (
    CSI + "?1049l" + CSI + "r" + RESET + CSI + "?25h" + CSI + "H" + CSI + "2J"
)

WORDS = (
    "alpha build cache check commit config daemon delta deploy diff engine event fetch "
    "frame graph handle index layout lease merge module node output packet pane parse "
    "patch probe query queue render replay route sample scroll session shard signal "
    "socket stream sync task tile token trace update vector window worker yield"
).split()
VERBS = "Thinking Pondering Reading Editing Searching Compiling Testing Planning".split()
SPINNER = "·✢✳✶✻✽✻✶✳✢"
FG = (31, 32, 33, 34, 35, 36, 37, 90, 91, 92, 93, 94, 95, 96)
BARS = "▁▂▃▄▅▆▇█"
BRAILLE = "⣀⣄⣤⣦⣶⣷⣿"
MASK = (1 << 64) - 1


class Rng:
    """splitmix64: the same numbers on every Python version, unlike `random.Random`'s methods."""

    def __init__(self, seed):
        self.state = int.from_bytes(
            hashlib.sha256(str(seed).encode()).digest()[:8], "big"
        )

    def next(self):
        self.state = (self.state + 0x9E3779B97F4A7C15) & MASK
        z = self.state
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & MASK
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & MASK
        return z ^ (z >> 31)

    def randrange(self, n):
        return self.next() % n

    def randint(self, low, high):
        return low + self.randrange(high - low + 1)

    def choice(self, items):
        return items[self.randrange(len(items))]

    def random(self):
        return (self.next() >> 11) / float(1 << 53)

    def uniform(self, low, high):
        return low + (high - low) * self.random()


def at(row, col):
    """Moves to a 1-based row and column."""
    return f"{CSI}{row};{col}H"


def words(rng, count):
    return " ".join(rng.choice(WORDS) for _ in range(count))


def clip(text, width):
    return text[: max(0, width)]


def colored(rng, text):
    return f"{CSI}{rng.choice(FG)}m{text}{RESET}"


# --- workloads: each yields one str per tick (empty when nothing is written) ---


def scroll(rng, cols, rows, lps=20):
    """A shell printing colored log lines at `lps` lines a second; one in 8 wraps."""
    tick = 0
    number = 0
    while True:
        due = (
            tick + 1
        ) * lps // TICKS_PER_SECOND - tick * lps // TICKS_PER_SECOND
        out = []
        for _ in range(due):
            number += 1
            length = (
                cols + cols // 2
                if rng.randrange(8) == 0
                else rng.randint(cols // 3, cols - 2)
            )
            body = words(rng, length // 4)
            out.append(
                f"{CSI}2m{number:06d}{RESET} {colored(rng, rng.choice(WORDS))} {clip(body, length - 16)}\r\n"
            )
        tick += 1
        yield "".join(out)


def flood(rng, cols, rows, bps=600_000):
    """Output as fast as a `cat` of a large log, at a fixed `bps` bytes a second."""
    number = 0
    per_tick = max(1, bps // TICKS_PER_SECOND)
    while True:
        out = []
        size = 0
        while size < per_tick:
            number += 1
            line = f"{number} {words(rng, rng.randint(3, 12))}\r\n"
            out.append(line)
            size += len(line.encode())
        yield "".join(out)


def ink(rng, cols, rows):
    """Claude Code style (Ink): a status block redrawn whole about 10 times a second
    below the conversation, with completed messages and tool output pushed above it.
    As Ink's log-update does, each redraw erases the previous block's rows plus the
    line after it, writes the block with a trailing newline and keeps the cursor hidden."""
    width = max(10, cols - 1)
    shown = 0
    tick = 0
    tokens = 0
    verb = rng.choice(VERBS)
    next_message = rng.randint(150, 400)

    def block():
        seconds = tick // TICKS_PER_SECOND
        spin = SPINNER[(tick // 5) % len(SPINNER)]
        detail = clip(
            f"{verb}… ({seconds}s · ↑ {tokens / 1000:.1f}k tokens · esc to interrupt)",
            width - 2,
        )
        head, _, tail = detail.partition(" (")
        status = f"{CSI}38;5;209m{spin}{RESET} {head}" + (
            f" {CSI}2m({tail}{RESET}" if tail else ""
        )
        return [
            status,
            "",
            "╭" + "─" * (width - 2) + "╮",
            "│ > " + " " * (width - 5) + "│",
            "╰" + "─" * (width - 2) + "╯",
            f"{CSI}2m" + clip("  ? for shortcuts", width) + RESET,
        ]

    def erase(count):
        # ansi-escapes' eraseLines, as Ink's log-update writes it.
        if count == 0:
            return ""
        return (CSI + "2K" + CSI + "1A") * (count - 1) + CSI + "2K" + CSI + "G"

    def message():
        lines = []
        if rng.randrange(3) == 0:
            lines.append(
                f"{CSI}32m⏺{RESET} {CSI}1mBash{RESET}("
                + clip(words(rng, 3), width - 9)
                + ")"
            )
            for index in range(rng.choice((2, 4, 24, 40))):
                prefix = "  ⎿  " if index == 0 else "     "
                lines.append(
                    prefix + clip(words(rng, rng.randint(3, 10)), width - 6)
                )
        else:
            lines.append(f"{CSI}37m⏺{RESET} " + clip(words(rng, 12), width - 3))
            for _ in range(rng.randint(1, 6)):
                lines.append(
                    "  " + clip(words(rng, rng.randint(6, 14)), width - 3)
                )
        lines.append("")
        return lines

    while True:
        out = HIDE_CURSOR if tick == 0 else ""
        if tick == next_message:
            out += erase(shown) + "\r\n".join(message()) + "\r\n"
            shown = 0
            verb = rng.choice(VERBS)
            next_message = tick + rng.randint(150, 400)
        if tick % 5 == 0 or not shown:
            tokens += rng.randint(5, 60)
            lines = block()
            out += erase(shown) + "\r\n".join(lines) + "\r\n"
            shown = len(lines) + 1
        tick += 1
        yield out


def ratatui(rng, cols, rows):
    """Codex style (ratatui): an inline viewport at the bottom whose status word
    shimmers about 25 times a second, with history inserted above it through a
    scroll region."""
    height = min(6, max(4, rows // 4))
    top = rows - height + 1
    status_row = top + 1
    composer_row = top + height - 2
    word = "Working"
    tick = 0
    next_history = rng.randint(100, 300)

    def viewport():
        out = []
        for offset in range(height):
            out.append(at(top + offset, 1) + CSI + "2K")
        out.append(
            at(composer_row, 1)
            + f"{CSI}1m›{RESET} "
            + f"{CSI}2m"
            + clip("Ask Codex to do anything", cols - 3)
            + RESET
        )
        out.append(
            at(rows, 1)
            + f"{CSI}2m"
            + clip("  ⏎ send   ⌃J newline   ⌃C quit", cols - 1)
            + RESET
        )
        return "".join(out)

    def shimmer():
        band = (tick // 2) % (len(word) + 6) - 3
        cells = [at(status_row, 1), f"{CSI}2m•{RESET} "]
        for index, char in enumerate(word[: max(0, cols - 3)]):
            level = max(0, 3 - abs(index - band))
            grey = 110 + 48 * level
            cells.append(f"{CSI}38;2;{grey};{grey};{grey}m{char}")
        seconds = tick // TICKS_PER_SECOND
        suffix = clip(f" ({seconds}s • esc to interrupt)", cols - 3 - len(word))
        cells.append(f"{RESET}{CSI}2m{suffix}{RESET}{CSI}K")
        return "".join(cells)

    def insert_history(lines):
        out = [CSI + "s", f"{CSI}1;{top - 1}r", at(top - 1, 1)]
        for line in lines:
            out.append("\r\n" + line)
        out.append(CSI + "r" + CSI + "u")
        return "".join(out)

    while True:
        out = ""
        if tick == 0:
            out += viewport()
        if tick == next_history:
            count = rng.choice((1, 2, 3, 12, 30))
            out += insert_history(
                [
                    colored(rng, "•")
                    + " "
                    + clip(words(rng, rng.randint(4, 12)), cols - 3)
                    for _ in range(count)
                ]
            )
            next_history = tick + rng.randint(100, 300)
        if tick % 2 == 0:
            out += shimmer()
        tick += 1
        yield out


def top_like(rng, cols, rows):
    """`top`: a full-screen table repainted every second, cursor hidden."""
    tick = 0
    while True:
        out = ""
        if tick % TICKS_PER_SECOND == 0:
            lines = [
                f"top - {tick // 3000:02d}:{tick // 50 % 60:02d} up 23 days,  2 users,  load average: "
                f"{rng.random():.2f}, {rng.random():.2f}, {rng.random():.2f}",
                f"Tasks: {rng.randint(120, 160)} total,   {rng.randint(1, 4)} running",
                f"%Cpu(s): {rng.uniform(0, 30):4.1f} us, {rng.uniform(0, 10):4.1f} sy, {rng.uniform(60, 99):4.1f} id",
                f"MiB Mem :  15956.3 total,  {rng.uniform(100, 900):7.1f} free",
            ]
            lines = [clip(line, cols) for line in lines] + [
                "",
                f"{CSI}7m{clip('    PID USER      PR  NI    VIRT    RES  S  %CPU  %MEM COMMAND'.ljust(cols), cols)}{RESET}",
            ]
            for _ in range(rows - len(lines)):
                lines.append(
                    clip(
                        f"{rng.randint(1, 99999):7d} user      20   0 {rng.randint(1000, 99999):7d} "
                        f"{rng.randint(100, 9999):6d}  S {rng.uniform(0, 9):5.1f} {rng.uniform(0, 5):5.1f} "
                        f"{rng.choice(WORDS)}",
                        cols,
                    )
                )
            out = (
                (ALT_ON + HIDE_CURSOR if tick == 0 else "")
                + CSI
                + "H"
                + "".join(
                    at(row + 1, 1) + line + CSI + "K"
                    for row, line in enumerate(lines[:rows])
                )
            )
        tick += 1
        yield out


def btop(rng, cols, rows):
    """btop: boxed panels with graphs and many colors, repainted every second, cursor hidden."""
    tick = 0
    history = [rng.randrange(len(BARS)) for _ in range(cols)]
    while True:
        out = ""
        if tick % TICKS_PER_SECOND == 0:
            history = history[1:] + [rng.randrange(len(BARS))]
            parts = [ALT_ON + HIDE_CURSOR] if tick == 0 else []
            half = rows // 2
            for row0, height, title in (
                (1, half, "cpu"),
                (half + 1, rows - half, "proc"),
            ):
                parts.append(
                    at(row0, 1)
                    + f"{CSI}38;5;{rng.randint(17, 231)}m╭─ {title} "
                    + "─" * max(0, cols - 5 - len(title))
                    + "╮"
                    + RESET
                )
                for row in range(row0 + 1, row0 + height - 1):
                    if title == "cpu":
                        level = (row - row0) / max(1, height - 2)
                        cells = "".join(
                            f"{CSI}38;2;{80 + 7 * (v % 25)};{200 - 20 * v};{120}m{BARS[v] if v / len(BARS) >= 1 - level else ' '}"
                            for v in history[: cols - 2]
                        )
                    else:
                        cells = f"{CSI}38;5;{rng.randint(17, 231)}m" + clip(
                            f"{rng.randint(1, 99999):>6} {rng.choice(WORDS):<10} {BRAILLE[rng.randrange(len(BRAILLE))] * 6} "
                            f"{rng.uniform(0, 99):5.1f}%",
                            cols - 2,
                        ).ljust(cols - 2)
                    parts.append(at(row, 1) + "│" + cells + RESET + "│")
                parts.append(
                    at(row0 + height - 1, 1) + "╰" + "─" * (cols - 2) + "╯"
                )
            out = "".join(parts)
        tick += 1
        yield out


def pager(rng, cols, rows):
    """`less`: one line every 100 ms with its prompt on the bottom row, and a whole
    page every few seconds."""
    tick = 0
    next_page = rng.randint(150, 300)

    def text():
        return clip(words(rng, rng.randint(2, 14)), cols - 1)

    while True:
        out = ""
        if tick == 0 or tick == next_page:
            out = (
                (ALT_ON if tick == 0 else CSI + "H" + CSI + "2J")
                + "".join(at(row, 1) + text() for row in range(1, rows))
                + at(rows, 1)
                + ":"
            )
            if tick:
                next_page = tick + rng.randint(150, 300)
        elif tick % 5 == 0:
            out = "\r" + CSI + "K" + text() + "\r\n:"
        tick += 1
        yield out


def vim(rng, cols, rows):
    """vim: a text area scrolled through a scroll region five lines a second, under
    a status line whose clock ticks every second."""
    tick = 0
    bottom = rows - 2

    def code():
        indent = " " * (4 * rng.randrange(3))
        keyword = rng.choice(("fn", "let", "if", "for", "match"))
        name = rng.choice(WORDS)
        rest = f"({words(rng, 2)}) {{"
        # Clip the visible text, then color what is left of the keyword and name.
        visible = clip(f"{indent}{keyword} {name}{rest}", cols - 1)
        keyword_end = min(len(visible), len(indent) + len(keyword))
        name_end = min(len(visible), keyword_end + 1 + len(name))
        return (
            visible[: len(indent)]
            + f"{CSI}33m{visible[len(indent) : keyword_end]}{RESET}"
            + visible[keyword_end : keyword_end + 1]
            + f"{CSI}36m{visible[keyword_end + 1 : name_end]}{RESET}"
            + visible[name_end:]
        )

    def status():
        seconds = tick // TICKS_PER_SECOND
        line = f" main.rs [+]  {seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"
        return (
            at(rows - 1, 1) + CSI + "7m" + clip(line.ljust(cols), cols) + RESET
        )

    while True:
        out = ""
        if tick == 0:
            out = (
                ALT_ON
                + "".join(at(row, 1) + code() for row in range(1, bottom + 1))
                + status()
            )
        else:
            if tick % 10 == 0:
                out += (
                    f"{CSI}1;{bottom}r"
                    + at(bottom, 1)
                    + "\n"
                    + at(bottom, 1)
                    + code()
                    + CSI
                    + "r"
                )
            if tick % TICKS_PER_SECOND == 0:
                out += status()
        tick += 1
        yield out


def idle(rng, cols, rows):
    """A quiet shell: a prompt, then nothing."""
    yield "$ "
    while True:
        yield ""


def prompt(rng, cols, rows):
    """A lightly used shell: a short command and its output every few seconds."""
    tick = 0
    next_command = rng.randint(150, 350)
    while True:
        out = "$ " if tick == 0 else ""
        if tick == next_command:
            out = (
                clip(f"{rng.choice(WORDS)} {words(rng, 2)}", cols - 3)
                + "\r\n"
                + "".join(
                    clip(words(rng, rng.randint(3, 9)), cols - 1) + "\r\n"
                    for _ in range(rng.randint(1, 3))
                )
                + "$ "
            )
            next_command = tick + rng.randint(150, 350)
        tick += 1
        yield out


KINDS = {
    "scroll": scroll,
    "flood": flood,
    "ink": ink,
    "ratatui": ratatui,
    "top": top_like,
    "btop": btop,
    "pager": pager,
    "vim": vim,
    "idle": idle,
    "prompt": prompt,
}


def frames(kind, seed, cols, rows, **options):
    """The bytes of each tick of `kind`, a pure function of these arguments."""
    rng = Rng(f"{kind}:{seed}:{cols}x{rows}")
    first = True
    for text in KINDS[kind](rng, cols, rows, **options):
        if first:
            text = START + text
            first = False
        yield text.encode()


def options(args):
    """Keyword options for a kind from parsed arguments."""
    if args.kind == "scroll":
        return {"lps": args.lps}
    if args.kind == "flood":
        return {"bps": args.bps}
    return {}


def size(stream):
    try:
        columns, lines = os.get_terminal_size(stream.fileno())
        return max(10, columns), max(5, lines)
    except OSError:
        return 80, 24


def raw_output(stream):
    """Turns off the tty's output processing, so `\\n` stays `\\n` and tmux gets frames()
    exactly. Returns what puts the settings back."""
    if not stream.isatty():
        return lambda: (
            None
        )  # A pipe or file: the bytes already pass through unchanged.
    import termios

    saved = termios.tcgetattr(stream.fileno())
    attributes = termios.tcgetattr(stream.fileno())
    attributes[1] &= ~termios.OPOST
    termios.tcsetattr(stream.fileno(), termios.TCSANOW, attributes)
    return lambda: termios.tcsetattr(stream.fileno(), termios.TCSADRAIN, saved)


def run(args):
    """Writes the workload paced at 50 ticks a second until --seconds elapse."""
    resized = []
    signal.signal(signal.SIGWINCH, lambda *_: resized.append(1))
    out = sys.stdout.buffer
    restore = raw_output(sys.stdout)
    cols, rows = size(sys.stdout)
    attempt = 0
    stream = frames(args.kind, args.seed, cols, rows, **options(args))
    start = time.monotonic()
    tick = 0
    try:
        while tick < args.seconds * TICKS_PER_SECOND:
            if resized:
                resized.clear()
                attempt += 1
                cols, rows = size(sys.stdout)
                stream = frames(
                    args.kind,
                    f"{args.seed}.{attempt}",
                    cols,
                    rows,
                    **options(args),
                )
            chunk = next(stream)
            if chunk:
                out.write(chunk)
                out.flush()
            tick += 1
            delay = start + tick * TICK - time.monotonic()
            if delay > 0:
                time.sleep(delay)
    except BrokenPipeError:
        # The reader went away (a pipe into `head`): stop quietly.
        os.dup2(os.open(os.devnull, os.O_WRONLY), sys.stdout.fileno())
    finally:
        restore()


def tmux_ensure(windows, session=SESSION):
    """tmux commands that give the session five slot windows named w0..w4, kept when
    their workload exits. `windows` are the session's (index, name) pairs, or None when
    it doesn't exist. A window already named for a slot keeps it, so running this again
    never moves a slot; missing slots take the other windows in index order, then new ones."""
    names = [f"w{slot}" for slot in range(SLOTS)]
    commands = []
    if windows is None:
        commands.append(
            [
                "tmux",
                "new-session",
                "-d",
                "-s",
                session,
                "-n",
                "w0",
                "-x",
                "80",
                "-y",
                "24",
            ]
        )
        windows = [(0, "w0")]
    named = {name for _, name in windows if name in names}
    spare = [index for index, name in sorted(windows) if name not in names]
    for name in names:
        if name in named:
            continue
        if spare:
            commands.append(
                [
                    "tmux",
                    "rename-window",
                    "-t",
                    f"={session}:{spare.pop(0)}",
                    name,
                ]
            )
        else:
            commands.append(
                ["tmux", "new-window", "-d", "-t", f"={session}:", "-n", name]
            )
    for slot in range(SLOTS):
        commands.append(
            [
                "tmux",
                "set-option",
                "-w",
                "-t",
                f"={session}:w{slot}",
                "remain-on-exit",
                "on",
            ]
        )
    return commands


def tmux_run(slot, kind, extra, script, session=SESSION):
    """Returns the tmux command that replaces a slot's workload, keeping its tmux IDs.

    The options are checked here, since a workload that exits at once leaves a dead pane.
    """
    if not 0 <= slot < SLOTS:
        raise ValueError(f"slot must be 0..{SLOTS - 1}")
    try:
        with contextlib.redirect_stderr(io.StringIO()):
            parser().parse_args(["run", kind, *extra])
    except SystemExit as error:
        raise ValueError(
            f"bad options for {kind}: {' '.join(extra)}"
        ) from error
    command = " ".join(
        shlex.quote(part) for part in ["python3", script, "run", kind, *extra]
    )
    return [
        "tmux",
        "respawn-pane",
        "-k",
        "-t",
        f"={session}:w{slot}.{{top-left}}",
        command,
    ]


def _signal_pane_group(pid, sig, killpg=os.killpg, kill=os.kill):
    """Signals `pid`'s process group (falling back to `pid` itself), ignoring gone/unowned pids."""
    try:
        killpg(pid, sig)
    except (ProcessLookupError, PermissionError):
        try:
            kill(pid, sig)
        except (ProcessLookupError, PermissionError):
            pass


def drain_slot_before_respawn(
    slot,
    session=SESSION,
    run=subprocess.run,
    killpg=os.killpg,
    kill=os.kill,
    monotonic=time.monotonic,
    sleep=time.sleep,
    term_wait=1.0,
    dead_wait=5.0,
    control_drain=0.2,
):
    """Stops any running workload in `slot` and drains attached control clients before respawning.

    On tmux 3.2a-3.7c, `respawn-pane -k` while a control client lags on that pane can crash the
    tmux server (`tmux/tmux#5498`, fixed in tmux 3.8). Stopping the workload process group, waiting
    for `#{pane_dead} == 1`, and letting attached control clients flush avoids concurrent unread
    pane buffers during respawn.
    """
    target = f"={session}:w{slot}.{{top-left}}"
    probe = run(
        [
            "tmux",
            "display-message",
            "-p",
            "-t",
            target,
            "#{pane_pid} #{pane_dead}",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    if probe.returncode != 0:
        return
    parts = probe.stdout.strip().split()
    if len(parts) != 2:
        return
    pid_text, dead = parts
    if dead != "1" and pid_text.isascii() and pid_text.isdigit():
        pid = int(pid_text)
        if pid > 1 and pid not in (os.getpid(), os.getpgrp()):
            # Send SIGTERM for workloads and SIGHUP so interactive shells exit promptly.
            _signal_pane_group(pid, signal.SIGTERM, killpg=killpg, kill=kill)
            _signal_pane_group(pid, signal.SIGHUP, killpg=killpg, kill=kill)
            start = monotonic()
            escalated = False
            while True:
                check = run(
                    [
                        "tmux",
                        "display-message",
                        "-p",
                        "-t",
                        target,
                        "#{pane_dead}",
                    ],
                    capture_output=True,
                    text=True,
                    check=False,
                )
                if check.returncode != 0 or check.stdout.strip() == "1":
                    break
                elapsed = monotonic() - start
                if elapsed >= dead_wait:
                    break
                if not escalated and elapsed >= term_wait:
                    _signal_pane_group(
                        pid, signal.SIGKILL, killpg=killpg, kill=kill
                    )
                    escalated = True
                sleep(0.05)
    clients = run(
        [
            "tmux",
            "list-clients",
            "-t",
            f"={session}",
            "-F",
            "#{client_control_mode}",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    if clients.returncode == 0 and "1" in clients.stdout.splitlines():
        sleep(control_drain)
        run(
            ["tmux", "display-message", "-p", "-t", target, "#{pane_dead}"],
            capture_output=True,
            text=True,
            check=False,
        )


def session(args):
    script = os.path.abspath(__file__)
    if args.action == "ensure":
        if args.slot is not None or args.kind or args.extra:
            raise SystemExit(
                "gen.py: session ensure takes no arguments (put --session before the action)"
            )
        listed = subprocess.run(
            [
                "tmux",
                "list-windows",
                "-t",
                f"={args.session}",
                "-F",
                "#{window_index} #{window_name}",
            ],
            capture_output=True,
            text=True,
        )
        windows = None
        if listed.returncode == 0:
            windows = [
                (int(index), name)
                for index, _, name in (
                    line.partition(" ") for line in listed.stdout.splitlines()
                )
            ]
        for command in tmux_ensure(windows, args.session):
            subprocess.run(command, check=True)
        return
    command = tmux_run(args.slot, args.kind, args.extra, script, args.session)
    drain_slot_before_respawn(args.slot, args.session)
    subprocess.run(command, check=True)


def parser():
    top = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = top.add_subparsers(dest="command", required=True)
    runner = commands.add_parser("run")
    runner.add_argument("kind", choices=sorted(KINDS))
    runner.add_argument("--seed", default="1")
    runner.add_argument("--lps", type=int, default=20)
    runner.add_argument("--bps", type=int, default=600_000)
    runner.add_argument("--seconds", type=float, default=float("inf"))
    sessions = commands.add_parser("session")
    # Before the positionals: `extra` takes the rest of the line.
    sessions.add_argument(
        "--session", default=SESSION, help="tmux session, one per phone"
    )
    sessions.add_argument("action", choices=("ensure", "run"))
    sessions.add_argument("slot", type=int, nargs="?")
    sessions.add_argument("kind", nargs="?")
    sessions.add_argument("extra", nargs=argparse.REMAINDER)
    commands.add_parser("kinds")
    return top


def main(argv=None):
    args = parser().parse_args(argv)
    if args.command == "kinds":
        print("\n".join(sorted(KINDS)))
    elif args.command == "run":
        run(args)
    else:
        if args.action == "run" and (args.slot is None or args.kind is None):
            sys.exit("usage: gen.py session run SLOT KIND [RUN OPTIONS]")
        try:
            session(args)
        except ValueError as error:
            sys.exit(str(error))


if __name__ == "__main__":
    main()
