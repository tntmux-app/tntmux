#!/usr/bin/env python3
"""Records what Gboard sends TNTmux's keyboard connection, as fixtures the host tests replay
(docs/keyboard.md, "Gboard traces").

    gboard-trace.py build [--with-tests]        a debug APK that logs the keyboard's calls, the screen and the bytes sent,
                                                and its instrumentation APK too (the live nightly's setup)
    gboard-trace.py record SERIAL NAME STEPS [--line TEXT] [--copy TEXT] [--suggestions on|off]
                                                one trace, written to android/feature/desktop/src/test/resources/gboard-traces/
    gboard-trace.py live SERIAL --container C --session S --out DIR
                                                the live nightly's cases on the emulator's pinned Gboard, a trace each in DIR
    gboard-trace.py voice SERIAL --container C --session S
                                                voice-hello.json, as a person at the phone says "hello world"

`build` writes the logging into three tracked sources and restores them when it ends, stopped or not; it refuses to start
while they hold it, and check-repo-policy.py fails on a tree that does, so the logging is never committed. Install its APK (android/app/build/outputs/apk/debug/app-debug.apk) on a test phone (never one whose app must be
kept), with a tile of the harness's tmux session focused, and the usual debug build again once done: the trace build logs
every byte typed.

`record` sets the command line through tmux (after an OSC 52 copy of --copy's text, "\\n" for a line break), opens the
keyboard, runs STEPS (space-separated), and keeps the line before and after and the log: each call by which the keyboard
changes the editor (and its caps-mode reads), what the editor tells it, the screen before the cursor each time the
desktop's watch takes it, and the bytes sent.
--suggestions says how the app's Keyboard suggestions is set (on by default), for the replay to set it the same way.
Steps:
    type:WORD       tap each letter                 swipe:WORD      one finger through its letters
    tap:KEY         a key by its label (a, Shift, Delete, Space, Enter, Period, "Emoji button")
    glide:DX        hold the space bar, then move DX pixels
    delslide:DX     slide from Delete by DX pixels, without a hold
    suggest:WORD    tap that suggestion in the strip
    ime:LABEL       tap Gboard's own control of that label or description, "_" for each space (Text_editing)
    app:LABEL       tap the app's own control of that label or description, "_" for each space (Control_modifier)
    clip            tap the strip's chip of the text --copy put on the clipboard
    emoji:HEX       open the emoji panel, tap the emoji of those code points (1F600, or 1F62E-200D-1F4A8), then go back
    wait:MS
Fixtures hold test words only: nothing private goes in them.
"""

from __future__ import annotations

import base64
import datetime
import fcntl
import html
import importlib.util
import json
import os
import re
import shlex
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import traceback
import unicodedata
from pathlib import Path
from typing import Callable

ROOT = Path(__file__).resolve().parents[2]
FIXTURES = ROOT / "android/feature/desktop/src/test/resources/gboard-traces"
PATCHES = ROOT / "android/termlib/patches"
IME = "lib/src/main/java/org/connectbot/terminal/ImeInputView.kt"
ENGINE = (
    ROOT
    / "android/terminal/engine/src/main/kotlin/com/tntmux/terminal/engine/TermlibTerminalEngine.kt"
)
GBOARD = "com.google.android.inputmethod.latin"
TAG = "TntmuxTrace"
PROMPT = "$ "

TRACE_FUNCTION = """
// TNTmux: trace build only (scripts/android/gboard-trace.py): never committed.
internal fun traceIme(call: String, vararg args: Any?) {
    val list = org.json.JSONArray()
    for (arg in args) list.put(when (arg) {
        null -> org.json.JSONObject.NULL
        is CharSequence -> arg.toString()
        is KeyEvent -> org.json.JSONObject().put("action", arg.action).put("code", arg.keyCode).put("meta", arg.metaState)
        else -> arg
    })
    android.util.Log.d("TntmuxTrace", org.json.JSONObject().put("t", android.os.SystemClock.uptimeMillis())
        .put("call", call).put("args", list).toString())
}

// The keyboard's own calls, as it made them: the connection's calls to itself and to the platform's editor aren't logged.
internal fun tracedConnection(target: InputConnection, outAttrs: EditorInfo): InputConnection {
    traceIme("created", outAttrs.inputType, outAttrs.initialSelStart, outAttrs.initialSelEnd, target.getTextBeforeCursor(1024, 0))
    return object : android.view.inputmethod.InputConnectionWrapper(target, false) {
        override fun beginBatchEdit(): Boolean { traceIme("beginBatchEdit"); return super.beginBatchEdit() }
        override fun endBatchEdit(): Boolean { traceIme("endBatchEdit"); return super.endBatchEdit() }
        override fun setSelection(start: Int, end: Int): Boolean {
            traceIme("setSelection", start, end); return super.setSelection(start, end) }
        override fun setComposingRegion(start: Int, end: Int): Boolean {
            traceIme("setComposingRegion", start, end); return super.setComposingRegion(start, end) }
        override fun setComposingRegion(start: Int, end: Int, attribute: android.view.inputmethod.TextAttribute?): Boolean {
            traceIme("setComposingRegion", start, end); return super.setComposingRegion(start, end, attribute) }
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            traceIme("setComposingText", text, newCursorPosition); return super.setComposingText(text, newCursorPosition) }
        override fun setComposingText(text: CharSequence, newCursorPosition: Int,
            attribute: android.view.inputmethod.TextAttribute?): Boolean {
            traceIme("setComposingText", text, newCursorPosition); return super.setComposingText(text, newCursorPosition, attribute) }
        override fun finishComposingText(): Boolean { traceIme("finishComposingText"); return super.finishComposingText() }
        override fun deleteSurroundingText(before: Int, after: Int): Boolean {
            traceIme("deleteSurroundingText", before, after); return super.deleteSurroundingText(before, after) }
        override fun deleteSurroundingTextInCodePoints(before: Int, after: Int): Boolean {
            traceIme("deleteSurroundingTextInCodePoints", before, after)
            return super.deleteSurroundingTextInCodePoints(before, after) }
        override fun sendKeyEvent(event: KeyEvent): Boolean { traceIme("sendKeyEvent", event); return super.sendKeyEvent(event) }
        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            traceIme("commitText", text, newCursorPosition); return super.commitText(text, newCursorPosition) }
        override fun commitText(text: CharSequence, newCursorPosition: Int,
            attribute: android.view.inputmethod.TextAttribute?): Boolean {
            traceIme("commitText", text, newCursorPosition); return super.commitText(text, newCursorPosition, attribute) }
        override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int,
            attribute: android.view.inputmethod.TextAttribute?): Boolean {
            traceIme("replaceText", start, end, text, newCursorPosition)
            return super.replaceText(start, end, text, newCursorPosition, attribute) }
        override fun performContextMenuAction(id: Int): Boolean {
            traceIme("performContextMenuAction", id); return super.performContextMenuAction(id) }
        override fun performEditorAction(action: Int): Boolean {
            traceIme("performEditorAction", action); return super.performEditorAction(action) }
        override fun clearMetaKeyStates(states: Int): Boolean {
            traceIme("clearMetaKeyStates", states); return super.clearMetaKeyStates(states) }
        override fun commitCorrection(info: android.view.inputmethod.CorrectionInfo?): Boolean {
            traceIme("commitCorrection"); return super.commitCorrection(info) }
        override fun getCursorCapsMode(modes: Int): Int = super.getCursorCapsMode(modes).also { traceIme("caps", modes, it) }
    }
}
"""
ENGINE_LINE = "onKeyboardInput = { onKeyboardInput(it.copyOf()) },"
ENGINE_TRACE = (
    'onKeyboardInput = { android.util.Log.d("TntmuxTrace", org.json.JSONObject().put("t", '
    'android.os.SystemClock.uptimeMillis()).put("sent", android.util.Base64.encodeToString(it, '
    "android.util.Base64.NO_WRAP)).toString()); onKeyboardInput(it.copyOf()) },"
)
# Each instrumentation, as (file's text, its traced text): the editor's connections, and what it tells the keyboard.
CREATE = "    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {\n"
OUTGOING = (
    (
        CREATE,
        CREATE
        + "        // TNTmux: record each new connection.\n        return tracedConnection(createForTrace(outAttrs), outAttrs)\n"
        "    }\n\n    private fun createForTrace(outAttrs: EditorInfo): InputConnection {\n",
    ),
    (
        "inputMethodManager.updateSelection(view, selStart, selEnd, candidatesStart, candidatesEnd)",
        '/* TNTmux: record the reported selection. */ traceIme("report", selStart, selEnd, candidatesStart, candidatesEnd)\n'
        "            inputMethodManager.updateSelection(view, selStart, selEnd, candidatesStart, candidatesEnd)",
    ),
    (
        "{ view -> inputMethodManager.restartInput(view) }",
        '{ view -> /* TNTmux: record restarts. */ traceIme("restart"); inputMethodManager.restartInput(view) }',
    ),
)
DESKTOP = (
    ROOT
    / "android/termlib/src/main/kotlin/com/tntmux/terminal/gl/TerminalGlDesktopView.kt"
)
# The desktop's restarts, and the screen before the cursor as its watch takes it (the replay shows the same screen).
DESKTOP_TRACES = (
    (
        "context.getSystemService(InputMethodManager::class.java)?.restartInput(view)",
        'org.connectbot.terminal.traceIme("restart"); '
        "context.getSystemService(InputMethodManager::class.java)?.restartInput(view)",
    ),
    (
        "                    watchedLineForTesting = command\n",
        "                    watchedLineForTesting = command\n"
        '                    android.util.Log.d("TntmuxTrace", org.json.JSONObject().put("t", android.os.SystemClock.uptimeMillis())'
        '.put("screen", text).put("command", command).toString())\n',
    ),
)
KEYBOARD = (
    ROOT
    / "android/termlib/src/main/kotlin/com/tntmux/terminal/api/TerminalKeyboard.kt"
)
# The editor's text with each report: once the line settles, the line (docs/keyboard.md, "Invariants"), as the live
# nightly checks. And the text of a multi-line commit the app pasted, whose bytes go as a paste rather than the engine's
# keys.
KEYBOARD_TRACES = (
    (
        "view.onUpdateSelection(",
        'view.also { android.util.Log.d("TntmuxTrace", org.json.JSONObject().put("t", android.os.SystemClock.uptimeMillis())'
        '.put("text", buffer.toString()).toString()) }.onUpdateSelection(',
    ),
    (
        "                override fun paste(text: String) = onPaste(text, true)\n",
        "                override fun paste(text: String) = onPaste(text, true).also { pasted ->\n"
        '                    if (pasted) android.util.Log.d("TntmuxTrace", org.json.JSONObject().put("t", android.os.SystemClock.uptimeMillis())'
        '.put("pasted", text).toString())\n'
        "                }\n",
    ),
)


def instrument(source: str) -> str:
    """The patched ImeInputView with its connections wrapped in a logging one, and its reports and restarts logged."""
    for old, new in OUTGOING:
        if source.count(old) != 1:
            raise SystemExit(f"not found once in ImeInputView: {old.strip()}")
        source = source.replace(old, new)
    return source + TRACE_FUNCTION


def replaced(text: str, old: str, new: str, name: str) -> str:
    if text.count(old) != 1:
        raise SystemExit(f"not found once in {name}: {old}")
    return text.replace(old, new)


def interrupted(signum, frame):
    raise SystemExit(f"stopped by signal {signum}")


def trace_patch(work: Path) -> Path:
    """Export the trace commit on top of the same series the ordinary build uses."""
    scratch = work / "queue"
    subprocess.run(
        [
            sys.executable,
            ROOT / "scripts/android/termlib-queue.py",
            "import",
            scratch,
        ],
        check=True,
        timeout=90,
    )
    ime = scratch / IME
    ime.write_text(instrument(ime.read_text()))
    message = (
        "Trace Gboard input\n\nDescription: Record the IME calls in the trace build.\nOrigin: vendor\n"
        f"Forwarded: not-needed\nApplied-Upstream: no\nLast-Update: {datetime.date.today()}"
    )
    subprocess.run(
        ["git", "-C", scratch, "commit", "-qam", message],
        check=True,
        timeout=30,
    )
    exported = work / "mails"
    subprocess.run(
        [
            sys.executable,
            ROOT / "scripts/ci/patch_series.py",
            "export",
            scratch,
            exported,
            "--base",
            "queue-base",
        ],
        check=True,
        timeout=90,
    )
    return exported / (exported / "series").read_text().splitlines()[-1]


def build(tests: bool = False) -> None:
    series = PATCHES / "series"
    with series.open("r+b") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError as error:
            raise SystemExit(
                "a Gboard trace build is already using this checkout"
            ) from error
        build_with_trace(series, tests)


def build_with_trace(series: Path, tests: bool) -> None:
    if any(
        b"traceIme" in path.read_bytes() for path in PATCHES.glob("*.patch")
    ):
        raise SystemExit(
            "restore the termlib trace patch before building another trace"
        )
    saved = {
        path: path.read_bytes() for path in (series, ENGINE, DESKTOP, KEYBOARD)
    }
    for path, data in saved.items():
        if TAG.encode() in data or b"traceIme" in data:
            raise SystemExit(
                f"{path} already holds the trace logging: restore it from git first"
            )
    # A stop (a tool's timeout, say) still restores the sources: never a commit with the logging in it.
    handlers = {
        sig: signal.signal(sig, interrupted)
        for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT)
    }
    work = Path(tempfile.mkdtemp(prefix="gboard-trace-"))
    patch = None
    try:
        mail = trace_patch(work)
        destination = PATCHES / mail.name
        with destination.open("xb") as output:
            patch = destination
            output.write(mail.read_bytes())
        with series.open("a") as order:
            order.write(patch.name + "\n")
        ENGINE.write_text(
            replaced(ENGINE.read_text(), ENGINE_LINE, ENGINE_TRACE, ENGINE.name)
        )
        desktop = DESKTOP.read_text()
        for old, new in DESKTOP_TRACES:
            desktop = replaced(desktop, old, new, DESKTOP.name)
        DESKTOP.write_text(desktop)
        keyboard = KEYBOARD.read_text()
        for old, new in KEYBOARD_TRACES:
            keyboard = replaced(keyboard, old, new, KEYBOARD.name)
        KEYBOARD.write_text(keyboard)
        assemble_trace(tests)
    finally:
        # Not stopped again midway through the restore.
        for signum in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
            signal.signal(signum, signal.SIG_IGN)
        if patch is not None:
            for path, data in saved.items():
                path.write_bytes(data)
            patch.unlink(missing_ok=True)
        shutil.rmtree(work, ignore_errors=True)
        for signum, previous in handlers.items():
            signal.signal(signum, previous)


def assemble_trace(tests: bool) -> None:
    gradle = str(ROOT / "android/gradlew")
    tasks = [":app:assembleDebug"] + (
        [":app:assembleDebugAndroidTest"] if tests else []
    )
    # A single-use Gradle with its Kotlin compiler in process, as the nightly's seeds run: nothing it starts outlives it
    # beside the emulator the live nightly boots next.
    workers = min(4, len(os.sched_getaffinity(0)))
    subprocess.run(
        [
            gradle,
            "-p",
            "android",
            "-q",
            "--console=plain",
            "--no-daemon",
            f"--max-workers={workers}",
            "-Pkotlin.compiler.execution.strategy=in-process",
            "-Pkotlin.daemon.useFallbackStrategy=false",
            *tasks,
        ],
        check=True,
        cwd=ROOT,
    )
    print(
        f"trace build: {ROOT / 'android/app/build/outputs/apk/debug/app-debug.apk'}"
    )


class Phone:
    def __init__(self, serial: str, container: str, session: str):
        self.serial, self.container, self.session = serial, container, session

    # Calls that only read: adb fails some on a freshly booted or busy emulator (status 255), so they're tried again.
    READS = (
        ("shell", "dumpsys"),
        ("shell", "getprop"),
        ("shell", "wm", "size"),
        ("logcat", "-d"),
    )

    def adb(self, *args: str, timeout: float = 60) -> str:
        # A busy emulator can fail reads for seconds at a time (dumpsys exiting 255): retries over about 15 s.
        waits = (
            (1, 2, 4, 8)
            if any(args[: len(read)] == read for read in self.READS)
            else ()
        )
        for wait in (*waits, None):
            done = subprocess.run(
                [os.environ.get("ADB", "adb"), "-s", self.serial, *args],
                text=True,
                capture_output=True,
                timeout=timeout,
            )
            if done.returncode == 0:
                return done.stdout
            if wait is not None:
                time.sleep(wait)
        raise subprocess.CalledProcessError(
            done.returncode, done.args, done.stdout, done.stderr
        )

    def tmux(self, *args: str) -> str:
        command = " ".join(
            "'" + a.replace("'", "'\\''") + "'" for a in ("tmux", *args)
        )
        return subprocess.run(
            [
                "docker",
                "exec",
                self.container,
                "su",
                "tntmux",
                "-s",
                "/bin/sh",
                "-c",
                command,
            ],
            check=True,
            text=True,
            capture_output=True,
            timeout=60,
        ).stdout

    def line(self) -> str:
        """The cursor's row up to the cursor, less the prompt."""
        return self.row()[0]

    def row(self) -> tuple[str, str]:
        """The cursor's row up to the cursor, less the prompt, and the rest of the row from the cursor on."""
        x, y = map(
            int,
            self.tmux(
                "display", "-p", "-t", self.session, "#{cursor_x} #{cursor_y}"
            ).split(),
        )
        row = self.rows()[y]
        # The characters in the first x cells (an emoji takes two), and the prompt's trailing space capture-pane drops.
        text, cells = "", 0
        for char in row:
            width = (
                0
                if unicodedata.combining(char) or char == "\u200d"
                else (2 if unicodedata.east_asian_width(char) in "WF" else 1)
            )
            if cells + width > x:
                break
            text, cells = text + char, cells + width
        rest = row[len(text) :]
        text += " " * (x - cells)
        return (text[len(PROMPT) :] if text.startswith(PROMPT) else text), rest

    def rows(self) -> list[str]:
        return self.tmux("capture-pane", "-p", "-t", self.session).split("\n")

    def nodes(self) -> list[tuple[str, str, tuple[int, int, int, int]]]:
        # A dump taken while a window animates can fail with no file written (and uiautomator's status 0), and adb can
        # fail a call now and then: take another.
        for attempt in range(6):
            try:
                self.adb("shell", "rm", "-f", "/sdcard/gboard-trace.xml")
                self.adb(
                    "shell",
                    "uiautomator",
                    "dump",
                    "--windows",
                    "/sdcard/gboard-trace.xml",
                )
                xml = self.adb("shell", "cat", "/sdcard/gboard-trace.xml")
                break
            except subprocess.CalledProcessError:
                time.sleep(0.5)
        else:
            raise SystemExit("uiautomator can't dump the screen")
        found = []
        for node in re.findall(r"<node [^>]*>", xml):
            text = re.search(r' text="([^"]*)"', node).group(1)
            desc = re.search(r'content-desc="([^"]*)"', node).group(1)
            box = tuple(
                map(
                    int,
                    re.findall(
                        r"\d+", re.search(r'bounds="([^"]*)"', node).group(1)
                    ),
                )
            )
            found.append((text, desc, box))
        return found

    def keys(self) -> dict[str, tuple[int, int]]:
        """Gboard's keys by label, at the center of each key's whole cell, once they show and stay put (an emulator's
        take a while, and keys read while the keyboard slides up are a row off)."""
        last: dict[str, tuple[int, int]] = {}
        for _ in range(10):
            keys: dict[str, tuple[int, int]] = {}
            nodes = self.nodes()
            for _, desc, (x0, y0, x1, y1) in nodes:
                if desc and desc not in keys and y0 > 1200:
                    keys[desc] = ((x0 + x1) // 2, (y0 + y1) // 2)
            if "Space" in keys and "q" in keys and keys == last:
                break
            last = keys
            time.sleep(0.5)
        else:
            raise SystemExit("Gboard's keys aren't showing")
        # (The keyboard's top: its strip's, above the keys.)
        keys["strip"] = min(
            (
                y0
                for _, desc, (x0, y0, x1, y1) in nodes
                if desc == "Open features menu"
            ),
            default=keys["q"][1] - 300,
        )
        return keys

    def finger(self, points: list[tuple[int, int, int]]) -> None:
        """One finger from the first point through the rest, each (x, y, milliseconds to reach it)."""
        bench = importlib.util.spec_from_file_location(
            "bench", ROOT / "scripts/energy/bench.py"
        )
        b = importlib.util.module_from_spec(bench)
        bench.loader.exec_module(b)
        width, height = self.size()
        script = [
            b.uinput_register(width, height),
            {"id": 1, "command": "delay", "duration": 600},
        ]
        abs_ = b.EV_ABS

        def inject(events):
            script.append(
                {
                    "id": 1,
                    "command": "inject",
                    "events": events + [b.EV_SYN, 0, 0],
                }
            )

        def delay(ms):
            script.append({"id": 1, "command": "delay", "duration": ms})

        x, y, _ = points[0]
        inject(
            [
                abs_,
                b.ABS_MT_SLOT,
                0,
                abs_,
                b.ABS_MT_TRACKING_ID,
                700,
                abs_,
                b.ABS_MT_PRESSURE,
                30,
                abs_,
                b.ABS_MT_TOUCH_MAJOR,
                6,
                abs_,
                b.ABS_MT_POSITION_X,
                x,
                abs_,
                b.ABS_MT_POSITION_Y,
                y,
                b.EV_KEY,
                b.BTN_TOUCH,
                1,
                b.EV_KEY,
                b.BTN_TOOL_FINGER,
                1,
            ]
        )
        for tx, ty, ms in points[1:]:
            steps = max(1, ms // 16)
            for i in range(1, steps + 1):
                delay(ms // steps)
                inject(
                    [
                        abs_,
                        b.ABS_MT_SLOT,
                        0,
                        abs_,
                        b.ABS_MT_POSITION_X,
                        round(x + (tx - x) * i / steps),
                        abs_,
                        b.ABS_MT_POSITION_Y,
                        round(y + (ty - y) * i / steps),
                    ]
                )
            x, y = tx, ty
        delay(16)
        inject(
            [
                abs_,
                b.ABS_MT_SLOT,
                0,
                abs_,
                b.ABS_MT_TRACKING_ID,
                -1,
                b.EV_KEY,
                b.BTN_TOUCH,
                0,
                b.EV_KEY,
                b.BTN_TOOL_FINGER,
                0,
            ]
        )
        delay(300)
        with tempfile.NamedTemporaryFile(
            "w", suffix=".json", delete=False
        ) as handle:
            handle.write("\n".join(json.dumps(c) for c in script) + "\n")
        try:
            self.adb("push", handle.name, "/data/local/tmp/gboard-trace.json")
        finally:
            os.unlink(handle.name)
        self.adb(
            "shell", "uinput /data/local/tmp/gboard-trace.json", timeout=120
        )

    def size(self) -> tuple[int, int]:
        """The display's size, which the touch screen uinput registers covers."""
        found = re.search(
            r"(\d+)x(\d+)", self.adb("shell", "wm", "size").splitlines()[-1]
        )
        return int(found.group(1)), int(found.group(2))

    def input_type(self) -> int:
        """The input type of the editor the keyboard last started on: the platform's history lists the latest last, and
        ends where its record of the keyboard's showing and hiding begins."""
        history = (
            self.adb("shell", "dumpsys", "input_method")
            .partition("mStartInputHistory:")[2]
            .partition("mSoftInputShowHideHistory:")[0]
        )
        types = re.findall(r"inputType=0x([0-9a-f]+)", history)
        if not types:
            raise SystemExit("no editor in the input method's history")
        return int(types[-1], 16)

    def screenshot(self, path: Path) -> None:
        shot = subprocess.run(
            [
                os.environ.get("ADB", "adb"),
                "-s",
                self.serial,
                "exec-out",
                "screencap",
                "-p",
            ],
            capture_output=True,
            timeout=30,
        )
        if shot.returncode == 0 and shot.stdout:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(shot.stdout)

    def tap(self, x: int, y: int) -> None:
        self.adb("shell", "input", "tap", str(x), str(y))


def fresh_keyboard(phone: Phone) -> None:
    """The keyboard closed, then opened anew. (Back only while it shows: otherwise Back leaves the app.) Phone.keys()
    then waits for its keys to settle."""

    def shown() -> bool:
        return "mInputShown=true" in phone.adb(
            "shell", "dumpsys", "input_method"
        )

    if shown():
        phone.adb("shell", "input", "keyevent", "4")
        # A busy emulator's keyboard can take several seconds to go.
        deadline = time.monotonic() + 15
        while shown():
            if time.monotonic() > deadline:
                raise SystemExit("the keyboard didn't close")
            time.sleep(0.2)
    # The app's button can take a moment to show once its tile is Live, and a freshly booted emulator's System UI can put
    # its "isn't responding" dialog over it.
    deadline = time.monotonic() + 30
    while True:
        nodes = phone.nodes()
        show = [box for _, desc, box in nodes if desc == "Show keyboard"]
        if show:
            break
        if time.monotonic() > deadline:
            raise SystemExit("no Show keyboard button: is a tile focused?")
        if any("isn't responding" in text for text, _, _ in nodes):
            wait = [box for text, _, box in nodes if text == "Wait"]
            if wait:
                x0, y0, x1, y1 = wait[0]
                phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
        time.sleep(1)
    x0, y0, x1, y1 = show[0]
    phone.tap((x0 + x1) // 2, (y0 + y1) // 2)


def run_step(phone: Phone, keys: dict[str, tuple[int, int]], step: str) -> None:
    kind, _, value = step.partition(":")
    if kind == "type":
        for letter in value:
            phone.tap(*keys[letter])
            time.sleep(0.15)
    elif kind == "tap":
        phone.tap(*keys[value])
    elif kind == "swipe":
        centres = [keys[letter] for letter in value]
        points = [(*centres[0], 0), (*centres[0], 60)] + [
            (x, y, 110) for x, y in centres[1:]
        ]
        phone.finger(points)
    elif kind == "glide":
        x, y = keys["Space"]
        phone.finger([(x, y, 0), (x, y, 300), (x + int(value), y, 800)])
    elif kind == "delslide":
        x, y = keys["Delete"]
        phone.finger(
            [(x, y, 0), (x + int(value) // 3, y, 120), (x + int(value), y, 350)]
        )
    elif kind == "suggest":
        strip = [
            box
            for text, desc, box in phone.nodes()
            if value in (text, desc) and box[1] < keys["q"][1]
        ]
        if not strip:
            raise SystemExit(f"no suggestion {value!r} in the strip")
        x0, y0, x1, y1 = strip[0]
        phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
    elif kind == "app":
        label = value.replace("_", " ")
        found = [
            box for text, desc, box in phone.nodes() if label in (text, desc)
        ]
        if not found:
            raise SystemExit(f"no {label!r} on screen")
        x0, y0, x1, y1 = found[0]
        # In the trace too, so the replay presses it where the keyboard's calls show it was pressed.
        phone.adb(
            "shell",
            "log -t " + TAG + " " + shlex.quote(json.dumps({"app": label})),
        )
        phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
    elif kind == "ime":
        # Gboard's own controls by label or description (Open_features_menu, Text_editing, Paste), each in turn.
        label = value.replace("_", " ")
        found = [
            box
            for text, desc, box in phone.nodes()
            if label in (text, desc) and box[1] >= keys["strip"]
        ]
        if not found:
            raise SystemExit(f"no {label!r} on the keyboard")
        x0, y0, x1, y1 = found[0]
        phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
        time.sleep(0.8)
    elif kind == "clip":
        if "The most recently copied textual content" not in keys:
            raise SystemExit("no clipboard chip on the keyboard")
        phone.tap(*keys["The most recently copied textual content"])
    elif kind == "emoji":
        # VALUE is the emoji's code points in hex, joined by `-`. Gboard 18 labels its key "<emoji> emoji", 15 the bare emoji.
        label = "".join(chr(int(part, 16)) for part in value.split("-"))
        labels = {label, label + " emoji"}
        phone.tap(*keys["Emoji button"])
        time.sleep(1.5)
        found = [
            box
            for _, desc, box in phone.nodes()
            if html.unescape(desc) in labels
        ]
        if not found:
            # The panel opens on recent emoji once there are some.
            tab = [
                box
                for _, desc, box in phone.nodes()
                if desc == "Smileys and Emotions"
            ]
            if tab:
                x0, y0, x1, y1 = tab[0]
                phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
                time.sleep(1.0)
                found = [
                    box
                    for _, desc, box in phone.nodes()
                    if html.unescape(desc) in labels
                ]
        if not found:
            raise SystemExit(f"no emoji {label!r} in the panel")
        x0, y0, x1, y1 = found[0]
        phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
        time.sleep(0.8)
        back = [
            box for _, desc, box in phone.nodes() if desc == "Letter keyboard"
        ]
        if not back:
            raise SystemExit("no way back to the letters")
        x0, y0, x1, y1 = back[0]
        phone.tap((x0 + x1) // 2, (y0 + y1) // 2)
    elif kind == "wait":
        time.sleep(int(value) / 1000)
    else:
        raise SystemExit(f"unknown step {step!r}")
    time.sleep(0.6)


def logged(phone: Phone) -> list[dict]:
    """The trace build's log since it was last cleared."""
    events = []
    for entry in phone.adb(
        "logcat", "-d", "-s", f"{TAG}:D", "-v", "raw"
    ).splitlines():
        entry = entry.strip()
        if entry.startswith("{"):
            events.append(json.loads(entry))
    return events


def record(
    serial: str,
    name: str,
    steps: str,
    line: str,
    container: str,
    session: str,
    copy: str,
    suggestions: bool,
    directory: Path = FIXTURES,
    settle: Callable[[Phone], str] | None = None,
) -> Path:
    """One trace, written to DIRECTORY; SETTLE, if given, waits for the line after the steps instead of a fixed 1.5 s."""
    phone = Phone(serial, container, session)
    phone.tmux("send-keys", "-t", session, "C-e", "C-u")
    if copy:
        # The app puts its focused pane's OSC 52 copies on the clipboard, where Gboard offers them as a chip.
        data = base64.b64encode(copy.encode()).decode()
        phone.tmux(
            "send-keys",
            "-t",
            session,
            "-l",
            f"printf '\\033]52;c;{data}\\007'; clear",
        )
        phone.tmux("send-keys", "-t", session, "Enter")
        time.sleep(1.5)
    if line:
        phone.tmux("send-keys", "-t", session, "-l", line)
    time.sleep(0.8)
    # From before the keyboard opens, so the trace holds its connection's creation when opening it makes one.
    phone.adb("logcat", "-c")
    fresh_keyboard(phone)
    keys = phone.keys()
    # The editor's input type says whether Keyboard suggestions is on (a text field's, class 1) or off (TYPE_NULL).
    input_type = phone.input_type()
    if (input_type & 0xF == 1) != suggestions:
        raise SystemExit(
            f"--suggestions {'on' if suggestions else 'off'}, but the editor's input type is {input_type:#x}"
        )
    before = phone.line()
    before_events = logged(phone)
    before_editor = next(
        (
            event["text"] if "text" in event else event["args"][3]
            for event in reversed(before_events)
            if "text" in event
            or event.get("call") == "created"
            and len(event["args"]) > 3
        ),
        None,
    )
    for step in steps.split():
        run_step(phone, keys, step)
    if settle:
        after = settle(phone)
    else:
        time.sleep(1.5)
        after = phone.line()
    events = logged(phone)
    if not events:
        raise SystemExit("nothing logged: is the trace build installed?")
    for i, event in enumerate(events):
        if (
            "t" not in event
        ):  # an app control's tap, at the time of the first call after it
            event["t"] = next(
                (e["t"] for e in events[i + 1 :] if "t" in e),
                events[i - 1]["t"] if i else 0,
            )
    start = events[0]["t"]
    for event in events:
        event["t"] -= start
        if "sent" in event:
            event["sent"] = base64.b64decode(event["sent"]).decode(
                "utf-8", errors="surrogateescape"
            )
    version = re.search(
        r"versionName=(\S+)", phone.adb("shell", "dumpsys", "package", GBOARD)
    ).group(1)
    fixture = {
        "name": name,
        "steps": steps,
        "gboard": version,
        "device": phone.adb("shell", "getprop", "ro.product.model").strip(),
        "recorded": datetime.date.today().isoformat(),
        "suggestions": suggestions,
        "inputType": input_type,
        "prompt": PROMPT,
        "before": before,
        "beforeEditor": before_editor,
        "after": after,
        **({"clipboard": copy} if copy else {}),
        "sent": "".join(event.get("sent", "") for event in events),
        "events": events,
    }
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / f"{name}.json"
    path.write_text(json.dumps(fixture, indent=1, ensure_ascii=False) + "\n")
    print(
        f"{path}: {len(events)} events; line {before!r} -> {after!r}; sent {fixture['sent']!r}"
    )
    return path


# The emulator's Gboard, frozen with the pinned system image: on another, the run fails rather than test an unknown keyboard.
LIVE_GBOARD = "15.1.08.726012951-preload-x86_64"


def editor_text(events: list[dict]) -> str | None:
    """The editor's text as its last report told the keyboard (the trace build logs it with each)."""
    return next(
        (event["text"] for event in reversed(events) if "text" in event), None
    )


def committed(fixture: dict) -> str:
    return "".join(
        event["args"][0]
        for event in fixture["events"]
        if event.get("call") == "commitText"
    )


def settle(phone: Phone, limit: float = 12.0, wrapped: bool = False) -> str:
    """The pane's line once it has been unchanged 1.2 s and the editor holds it, or as it is after LIMIT seconds."""
    deadline = time.monotonic() + limit
    line, since = None, 0.0
    while True:
        now = phone.line()
        if now != line:
            line, since = now, time.monotonic()
        text = editor_text(logged(phone))
        matches = (
            text is not None and text.endswith(line)
            if wrapped
            else text == line
        )
        if (
            time.monotonic() - since >= 1.2
            and matches
            or time.monotonic() > deadline
        ):
            return line
        time.sleep(0.2)


# The live nightly's cases (docs/keyboard.md, "Live Gboard nightly"): name, steps, the line before, the clipboard, the tmux
# keys that start and end a program, and what the settled line shows beyond the editor's text. A swipe may decode
# differently from run to run, so its cases check the line against what Gboard committed, never the intended word.
LIVE_CASES = (
    ("typed", "type:echo", "", "", (), (), lambda f, p: f["after"] == "echo"),
    (
        "backspace",
        "type:echo tap:Delete",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"] == "ech",
    ),
    (
        "swiped",
        "swipe:hello",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"] == committed(f) != "",
    ),
    (
        "shift-swipe",
        "tap:Shift swipe:hello",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"] == committed(f) and f["after"][:1].isupper(),
    ),
    (
        "swipe-after-word",
        "swipe:hello",
        "echo ",
        "",
        (),
        (),
        lambda f, p: (
            committed(f).strip() != ""
            and f["after"] == "echo " + committed(f).lstrip()
        ),
    ),
    # The line is generated from the actual pane width below; Gboard must see the word before its swipe.
    (
        "swipe-after-wrap",
        "swipe:hello",
        "@wrapped-word",
        "",
        (),
        (),
        lambda f, p: (
            f["beforeEditor"] == f["beforeLogical"]
            and committed(f).startswith(" ")
            and committed(f).strip() != ""
            and editor_text(f["events"]) == f["beforeLogical"] + committed(f)
        ),
    ),
    (
        "autocorrect",
        "type:becuase tap:Space",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"] in ("becuase ", "because "),
    ),
    (
        "suggestion",
        "type:helo suggest:hello",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"].rstrip() == "hello",
    ),
    (
        "delete-gesture",
        "delslide:-450",
        "echo one two three",
        "",
        (),
        (),
        lambda f, p: (
            "echo one two three".startswith(f["after"])
            and len(f["after"]) < len("echo one two three")
        ),
    ),
    # The glide moved the keyboard's cursor, and the model kept it at the end, where the terminal's is.
    (
        "glide",
        "type:abc glide:-200 type:x",
        "echo ",
        "",
        (),
        (),
        lambda f, p: (
            f["after"] == "echo abcx"
            and any(
                event.get("call") == "setSelection" for event in f["events"]
            )
        ),
    ),
    (
        "emoji",
        "emoji:1F600",
        "echo ",
        "",
        (),
        (),
        lambda f, p: f["after"] == "echo \U0001f600",
    ),
    # The shell takes bracketed pastes (bash 5.1's default): the lines are its line, none of them run.
    (
        "clipboard",
        "clip",
        "",
        "echo one\necho two",
        (),
        (),
        lambda f, p: (
            f["after"] == "echo two"
            and "one" not in p.rows()
            and [event["pasted"] for event in f["events"] if "pasted" in event]
            == ["echo one\necho two"]
        ),
    ),
    (
        "enter",
        "type:echo tap:Space type:hi tap:Enter",
        "",
        "",
        (),
        (),
        lambda f, p: f["after"] == "" and "hi" in p.rows(),
    ),
    # A full-screen program: vi's insert mode (not Vi-compatible, which leaves backspaced characters on screen until Esc).
    (
        "vi",
        "type:vi tap:Space swipe:hello tap:Delete",
        "",
        "",
        (("-l", "vi -u NONE -N"), ("Enter",), ("i",)),
        (("Escape",), ("-l", ":q!"), ("Enter",)),
        lambda f, p: (
            f["after"].startswith("vi ") and len(f["after"]) < len(committed(f))
        ),
    ),
)


def live(serial: str, container: str, session: str, directory: Path) -> None:
    """Runs LIVE_CASES on the emulator's pinned Gboard, a trace each in DIRECTORY, and fails if any fails."""
    phone = Phone(serial, container, session)
    version = re.search(
        r"versionName=(\S+)", phone.adb("shell", "dumpsys", "package", GBOARD)
    ).group(1)
    if version != LIVE_GBOARD:
        raise SystemExit(
            f"Gboard {version}, not the pinned {LIVE_GBOARD}: re-capture and pin it deliberately"
        )
    failed = []

    def stopped(error: BaseException) -> str:
        def text(value: str | bytes | None) -> str:
            return (
                value.decode(errors="replace")
                if isinstance(value, bytes)
                else value or ""
            ).strip()

        # What the command said: its errors, else the end of its output.
        said = (
            text(getattr(error, "stderr", None))
            or text(getattr(error, "output", None))[-200:]
        )
        # A step that can't run says why; anything else, where it was raised.
        where = (
            ""
            if isinstance(error, (SystemExit, subprocess.SubprocessError))
            else " (at {0.filename}:{0.lineno})".format(
                traceback.extract_tb(error.__traceback__)[-1]
            )
        )
        return f"{type(error).__name__}: {error}{where}" + (
            f": {said}" if said else ""
        )

    for name, steps, line, copy, start, end, check in LIVE_CASES:
        began = time.monotonic()
        fixture = {"before": line, "after": None, "events": []}
        wrapped = line == "@wrapped-word"
        if wrapped:
            width = int(
                phone.tmux(
                    "display", "-p", "-t", session, "#{pane_width}"
                ).strip()
            )
            line = "x" * (width - len(PROMPT) - 3) + " word"
        # Anything that fails (a control that isn't shown, an adb or tmux call, the check) fails only its case; the next
        # starts afresh.
        try:
            for keys in start:
                phone.tmux("send-keys", "-t", session, *keys)
            path = record(
                serial,
                name,
                steps,
                line,
                container,
                session,
                copy,
                True,
                directory,
                (lambda p: settle(p, wrapped=wrapped)),
            )
            fixture = json.loads(path.read_text())
            if wrapped:
                fixture["beforeLogical"] = line
                path.write_text(
                    json.dumps(fixture, indent=1, ensure_ascii=False) + "\n"
                )
            text = editor_text(fixture["events"])
            rest = phone.row()[1]
            # The pane shows what the editor holds, the keyboard's view of the line, with the terminal's cursor at its end.
            problems = [
                problem
                for problem, bad in (
                    (
                        f"the pane shows {fixture['after']!r}, the editor holds {text!r}",
                        not (
                            text is not None and text.endswith(fixture["after"])
                        )
                        if wrapped
                        else fixture["after"] != text,
                    ),
                    (f"{rest!r} after the cursor", rest.strip() != ""),
                    ("not what the case expects", not check(fixture, phone)),
                )
                if bad
            ]
        except (SystemExit, Exception) as error:
            problems = [stopped(error)]
        if problems:
            # The screen as the case failed, beside its trace, before the case's program ends.
            try:
                phone.screenshot(directory / f"{name}-failed.png")
            except Exception as error:
                problems.append(f"no screenshot: {stopped(error)}")
        try:
            for keys in end:
                phone.tmux("send-keys", "-t", session, *keys)
        except Exception as error:
            problems.append(stopped(error))
        print(
            f"{name}: {'FAILED' if problems else 'ok'} in {time.monotonic() - began:.1f} s; "
            f"{fixture['before']!r} -> {fixture['after']!r}; committed {committed(fixture)!r}"
            + "".join(f"\n    {problem}" for problem in problems),
            flush=True,
        )
        if problems:
            failed.append(name)
            if name == LIVE_CASES[0][0]:
                raise SystemExit(
                    "the first case calibrates the keys: the rest would be noise"
                )
    if failed:
        raise SystemExit(f"failed: {', '.join(failed)} (traces in {directory})")


def voice(serial: str, container: str, session: str, tries: int = 3) -> None:
    """The voice trace (docs/keyboard.md, "Gboard traces"), as a person at the phone says "hello world" into Gboard's voice
    typing; kept only if heard."""
    phone = Phone(serial, container, session)
    keyboard = phone.adb(
        "shell", "settings", "get", "secure", "default_input_method"
    ).strip()
    if not keyboard.startswith(f"{GBOARD}/"):
        raise SystemExit(
            f"the phone's keyboard is {keyboard}, not Gboard: switch to Gboard first"
        )
    # Without the microphone, Gboard's voice key asks for it in a dialog over the app: granted for the trace, and taken
    # back after unless it was already, a hangup included.
    microphone = "android.permission.RECORD_AUDIO"
    granted = f"{microphone}: granted=true" in phone.adb(
        "shell", "dumpsys", "package", GBOARD
    )
    for signum in (signal.SIGTERM, signal.SIGHUP):
        signal.signal(signum, interrupted)
    work = Path(tempfile.mkdtemp(prefix="voice-trace-"))
    try:
        phone.adb("shell", "pm", "grant", GBOARD, microphone)
        for attempt in range(1, tries + 1):
            try:
                input(
                    'At the phone? Press Enter, then say "hello world" once the keyboard says "Speak now" (about 15 s'
                    " later). "
                )
            except EOFError:
                raise SystemExit(
                    "the voice trace needs a person at the phone, answering here"
                ) from None
            # Among the fixtures only once heard: a silent try leaves the one there as it was.
            path = record(
                serial,
                "voice-hello",
                "ime:Use_voice_typing wait:8000",
                "",
                container,
                session,
                "",
                True,
                work,
            )
            heard = json.loads(path.read_text())["after"]
            if "hello" in heard.lower():
                FIXTURES.mkdir(parents=True, exist_ok=True)
                print(f"kept as {shutil.move(path, FIXTURES / path.name)}")
                return
            print(
                f'heard {heard!r}, not "hello world"'
                + ("; once more" if attempt < tries else ""),
                flush=True,
            )
        raise SystemExit(f'no "hello" heard in {tries} tries')
    finally:
        for signum in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT):
            signal.signal(signum, signal.SIG_IGN)
        if not granted:
            phone.adb("shell", "pm", "revoke", GBOARD, microphone)
        shutil.rmtree(work, ignore_errors=True)


def main(argv: list[str]) -> None:
    if argv[:1] == ["build"] and argv[1:] in ([], ["--with-tests"]):
        build(tests=argv[1:] == ["--with-tests"])
    elif argv[:1] == ["record"] and len(argv) >= 4:
        options = {
            "--line": "",
            "--copy": "",
            "--suggestions": "on",
            "--container": "tntmux-hands-on",
            "--session": "hands",
        }
        rest = argv[4:]
        while rest:
            if (
                rest[0] not in options
                or len(rest) < 2
                or rest[0] == "--suggestions"
                and rest[1] not in ("on", "off")
            ):
                raise SystemExit(f"unknown option {rest[0]!r}\n{__doc__}")
            options[rest[0]] = rest[1]
            rest = rest[2:]
        record(
            argv[1],
            argv[2],
            argv[3],
            options["--line"],
            options["--container"],
            options["--session"],
            options["--copy"].replace("\\n", "\n"),
            options["--suggestions"] == "on",
        )
    elif (
        argv[:1] == ["live"]
        and len(argv) == 8
        and argv[2] == "--container"
        and argv[4] == "--session"
        and argv[6] == "--out"
    ):
        live(argv[1], argv[3], argv[5], Path(argv[7]))
    elif (
        argv[:1] == ["voice"]
        and len(argv) == 6
        and argv[2] == "--container"
        and argv[4] == "--session"
    ):
        voice(argv[1], argv[3], argv[5])
    else:
        raise SystemExit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
