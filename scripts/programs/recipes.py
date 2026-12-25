"""Ready screens, actions, and expectations for recording supported programs."""

import hashlib
from pathlib import Path
import re
import time

TEXT = "the quick brown fox jumps over the lazy dog while the cat sleeps by the warm fire"
# For a program that wraps its own input, where it breaks with no space: a URL longer than the widest scenario's row, which
# it breaks after its slashes; a word with nowhere to break, which it breaks to fill rows; words joined by hyphens, and
# dashes with spaces; Japanese and Korean, which break between characters. None wraps at a space where it could break
# with none, or after a word exactly a row wide, at either width: those screens show more than one input.
LONG_WORD = "see https://example.com/the/quick/brown/fox/jumps/over/the/lazy/dog/while/the/cat/sleeps/by/the/warm/fire now"
HASH = (
    "check "
    + hashlib.sha256(b"canary").hexdigest()
    + hashlib.sha256(b"tntmux").hexdigest()
    + " now"
)
DASHES = "a state-of-the-art-and-up-to-date-follow-up-to-the-well-known-run-of-the-mill-check-in - three - four ends here"
CJK = "雪が降る日は静かな町を歩いて帰りましょう 안녕하세요 반갑습니다 오늘 날씨가 정말 좋네요"
# For the same, the input boxes' harder cases: two lines pasted as the app's clipboard chip pastes them, the second
# indented and wrapping (OpenCode shows three lines or more, or a long paste, as a placeholder); an em dash and the
# ideographic spaces a Japanese keyboard types; and the cursor moved back into a long word's rows.
MULTI = (
    "fix this:\n    return x + 1 if the quick brown fox jumps over the lazy dog"
)
PUNCT = "I think the change looks fine overall—mostly ok 今日は\u3000とても良い天気ですね\u3000明日は\u3000雨が降るそうです now"
TYPED = {
    "type": TEXT,
    "long": LONG_WORD,
    "hash": HASH,
    "dashes": DASHES,
    "cjk": CJK,
    "punct": PUNCT,
    "cursor": LONG_WORD,
    "normal": TEXT,
}
PASTED = {"multi": MULTI}
# How many characters each scenario moves the cursor back over, with the Left key, once its text is in.
BACK = {"cursor": 20}
# The key each scenario ends with once its text is in, after which nothing is being edited. Escape returns the editor to
# its normal mode.
LEAVE = {"normal": "Escape"}
# Where the scenario shows little more at 80 columns than at 40.
NARROW = ("multi", "punct", "cursor", "normal")
# The "copy" scenario's prompt, and the stand-in model's one answer to it.
PROMPT = "say hello"
ANSWER = Path(__file__).with_name("answer.md").read_text().removesuffix("\n")
# The editors' and pager's long.txt: a line longer than the widest scenario.
LONG = "the quick brown fox jumps over the lazy dog while the cat sleeps by the warm fire and the rain keeps falling outside"
WIDTHS = (40, 80)
HEIGHT = 24
SHELL_PROMPT = r"[$%>#] *$"
# Each program: the screen that says it is ready for input (a regular expression, on the rows joined by newlines), the
# keys that start editing (vim's insert mode), whether it "cuts" a line too long for the screen at its edge (so shows
# only the part that fits) or shows a "tail" (its wraps not all marked, so its plugin may read only the line's end), and
# its scenarios. Those in TYPED type their text; "open" opens long.txt and types nothing,
# for the copy of its rows; "view" types nothing in a program that edits no text; "copy" sends PROMPT, then once the
# answer shows, each of the program's "copy" keys, each once the screen settles and then shows its pattern (if any).
# BOXED are those of a program that draws its own input box.
BOXED = ("type", "long", "hash", "dashes", "cjk", "multi", "punct", "cursor")
PROGRAMS = {
    "bash": {"ready": SHELL_PROMPT, "scenarios": ("type",)},
    "zsh": {"ready": SHELL_PROMPT, "scenarios": ("type",)},
    "fish": {"ready": SHELL_PROMPT, "scenarios": ("type",)},
    # vim's ruler: its file message is cut short at 40 columns.
    "vim": {"ready": r"All *$", "start": ("i",), "scenarios": ("type", "open")},
    # It has the terminal wrap a row only where it draws the row's last cell, and not a file it opens: so no `open`, whose
    # copy can't join its long line (docs/program-reference.md, "Limits"). Its normal mode is certain (a steady block cursor), unlike
    # vim's.
    "nvim": {
        "ready": r"All *$",
        "start": ("i",),
        "tail": True,
        "scenarios": ("type", "normal"),
    },
    "emacs": {"ready": r"(notes|long)\.txt", "scenarios": ("type", "open")},
    # The line's start scrolled out of view as it types, and long.txt's end cut, `>` in the last column.
    "nano": {"ready": r"\^G Help", "cuts": True, "scenarios": ("type", "open")},
    "less": {"ready": r"long\.txt|\(END\)", "scenarios": ("view",)},
    "claude": {"ready": r"\? for shortcuts", "scenarios": BOXED},
    # Its /copy opens a picker whose first row copies the whole answer.
    "codex": {
        "ready": r"\? for shortcuts",
        "scenarios": BOXED + ("copy",),
        "copy": (
            ("/copy", r"/copy"),
            ("Enter", r"enter copy"),
            ("Enter", None),
        ),
    },
    # Match the input box's bottom rail, which OpenCode draws at every width; its
    # footer drops "ctrl+p commands" at 40 columns on 2.6+.
    "opencode": {"ready": r"╹▀▀▀▀", "scenarios": BOXED},
    "gemini": {"ready": r"Type your message", "scenarios": BOXED},
    # Its prompt row, in either box: `❯` in its plain one, `┃` down its rail one's left where it knows the background,
    # as in a tile with an attached control client. The footer's "/ commands" is cut short at 40 columns.
    "copilot": {"ready": r"^[❯┃]", "scenarios": BOXED},
    "agy": {"ready": r"\? for shortcuts", "scenarios": BOXED},
}


def words(text: str) -> list[str]:
    """TEXT as a keyboard sends it word by word: each word after the first with its space before it."""
    return [
        word if i == 0 else " " + word for i, word in enumerate(text.split(" "))
    ]


def expected_input(scenario: str) -> str:
    """What the plugin must read before the cursor once SCENARIO's text is in: the line it ends, as the keyboard's editor
    holds one, short of what the cursor moved back over."""
    text = TYPED.get(scenario) or PASTED[scenario]
    return text[: len(text) - BACK.get(scenario, 0)].split("\n")[-1]


def widths(scenario):
    return WIDTHS[:1] if scenario in NARROW else WIDTHS


def expectation(program, scenario, width):
    spec = PROGRAMS[program]
    if scenario in LEAVE or scenario == "view":
        return {"input": None}
    if scenario == "open":
        return {"copy": LONG[: width - 1] if spec.get("cuts") else LONG}
    if scenario == "copy":
        return {"clipboard": ANSWER}
    expect = {"input": expected_input(scenario)}
    if spec.get("cuts") or spec.get("tail"):
        expect["tail"] = True
    return expect


def play(program, scenario, send, settle, wait_for_screen):
    """Run the recipe and return the exact input steps to store alongside its capture."""
    steps = []

    def emit(step):
        send(step)
        steps.append(step)

    def type_words(text):
        for word in words(text):
            emit({"text": word})
            time.sleep(0.15)  # Each word arrives as a separate swipe.

    spec = PROGRAMS[program]
    if scenario == "copy":
        type_words(PROMPT)
        for key, pattern in (
            ("Enter", re.escape(ANSWER.splitlines()[-1])),
            *spec["copy"],
        ):
            settle()  # Enter after a burst of text submits only once the program has read it.
            emit({"keys": key})
            if pattern:
                wait_for_screen(pattern)
    elif scenario in TYPED or scenario in PASTED:
        for key in spec.get("start", ()):
            emit({"keys": key})
            time.sleep(0.3)
        if scenario in PASTED:
            emit({"paste": PASTED[scenario]})
            time.sleep(0.5)
        else:
            type_words(TYPED[scenario])
        if scenario in BACK:
            emit({"keys": "Left", "repeat": BACK[scenario]})
        if scenario in LEAVE:
            settle()
            emit({"keys": LEAVE[scenario]})
    return steps
