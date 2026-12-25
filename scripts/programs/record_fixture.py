#!/usr/bin/env python3
"""Record one real program fixture inside an already provisioned Docker container."""

import argparse
import base64
import importlib.util
import json
import re
import shlex
import subprocess
import sys
import tempfile
import time
from pathlib import Path

recipe_spec = importlib.util.spec_from_file_location(
    "recipes", Path(__file__).with_name("recipes.py")
)
recipes = importlib.util.module_from_spec(recipe_spec)
recipe_spec.loader.exec_module(recipes)


def start_capture(tmux, session, raw):
    # The marker is written only after the pipe's child has drained stdin.
    tmux(
        "pipe-pane",
        "-O",
        "-t",
        session,
        f"cat > {shlex.quote(raw)} && touch {shlex.quote(raw + '.done')}",
    )
    tmux("send-keys", "-t", session, "Enter")


def finish_capture(tmux, run, session, raw):
    # Close the pipe, then read the cursor and screen in the same command list.
    # If tmux's screen is ahead of the pipe's bytes, replay rejects that take.
    cursor, shown = tmux(
        "pipe-pane",
        "-t",
        session,
        ";",
        "display",
        "-p",
        "-t",
        session,
        "#{cursor_x} #{cursor_y}",
        ";",
        "capture-pane",
        "-p",
        "-t",
        session,
    ).split("\n", 1)
    wait_for(
        lambda remaining: run(
            f"test -f {shlex.quote(raw + '.done')} && printf done",
            check=False,
            timeout=remaining,
        ),
        bool,
        5,
        "the tmux recording pipe finish",
    )
    data = base64.b64decode(run(f"base64 < {shlex.quote(raw)}", timeout=5))
    return data, shown.split("\n"), list(map(int, cursor.split()))


# The upstream release token in the executable's banner, including prerelease and build suffixes.
PROGRAM_VERSION = re.compile(r"[0-9][A-Za-z0-9.()+_-]*")


def known_version(version):
    return bool(
        version
        and not re.search(r"\s", version)
        and version.lower() not in {"unknown", "missing"}
    )


def tmux_version(run):
    banner = run("tmux -V").strip()
    prefix = "tmux "
    if not banner.startswith(prefix) or not known_version(
        banner[len(prefix) :]
    ):
        raise ValueError(f"cannot read tmux version from {banner!r}")
    return banner[len(prefix) :]


def program_version(run, command):
    output = run(shlex.join(command), timeout=25)
    for word in output.split():
        release = word.removeprefix("v").removesuffix(".")
        if PROGRAM_VERSION.fullmatch(release):
            return release
    raise ValueError(f"{shlex.join(command)} reported no version")


def write_fixture(
    path,
    program,
    scenario,
    width,
    height,
    command,
    title,
    steps,
    expect,
    capture,
    version,
    tmux_version,
):
    if not PROGRAM_VERSION.fullmatch(version) or not known_version(
        tmux_version
    ):
        raise ValueError(
            f"{program}: new recordings require program and tmux versions"
        )
    output, screen, cursor = capture
    with tempfile.NamedTemporaryFile(
        mode="w", encoding="utf-8", dir=path.parent, delete=False
    ) as stream:
        temporary = Path(stream.name)
        try:
            json.dump(
                {
                    "schemaVersion": 1,
                    "programVersion": version,
                    "tmuxVersion": tmux_version,
                    "program": program,
                    "scenario": scenario,
                    "width": width,
                    "height": height,
                    "command": command,
                    "title": title,
                    "steps": steps,
                    "expect": expect,
                    "output": base64.b64encode(output).decode(),
                    "screen": screen,
                    "cursor": cursor,
                },
                stream,
                indent=1,
                ensure_ascii=False,
            )
            stream.write("\n")
            stream.close()
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


class Recording:
    """One private tmux server in the fixture container."""

    def __init__(self, container):
        self.docker = ["docker", "exec", container]
        self.scratch = self.run(
            "mktemp -d /tmp/tntmux-recording.XXXXXX"
        ).strip()
        self.server = ["tmux", "-S", f"{self.scratch}/tmux", "-f", "/dev/null"]
        self.raw = f"{self.scratch}/output"

    def run(self, command, check=True, timeout=10):
        result = subprocess.run(
            [*self.docker, "sh", "-c", command],
            check=check,
            timeout=timeout,
            capture_output=True,
            text=True,
            encoding="utf-8",
        )
        return result.stdout

    def tmux(self, *args, check=True, timeout=10):
        return self.run(
            shlex.join([*self.server, *args]), check=check, timeout=timeout
        )

    def screen(self, timeout):
        return self.tmux("capture-pane", "-p", "-t", "fixture", timeout=timeout)

    def attach(self):
        return subprocess.Popen(
            [
                *self.docker[:2],
                "-i",
                *self.docker[2:],
                *self.server,
                "-C",
                "attach-session",
                "-r",
                "-f",
                "ignore-size,no-output",
                "-t",
                "fixture",
            ],
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def close(self):
        try:
            self.tmux("kill-server", check=False)
        finally:
            self.run(f"rm -rf -- {shlex.quote(self.scratch)}")


def send_step(tmux, run, server, session, step):
    if "keys" in step:
        tmux(
            "send-keys",
            "-t",
            session,
            "-N",
            str(step.get("repeat", 1)),
            "--",
            step["keys"],
        )
    elif "text" in step:
        tmux(
            "send-keys",
            "-t",
            session,
            "-H",
            *(f"{byte:02x}" for byte in step["text"].encode()),
        )
    else:
        run(
            f"printf %s {shlex.quote(step['paste'])} | {shlex.join(server)} load-buffer -b {shlex.quote(session)} -"
        )
        tmux("paste-buffer", "-p", "-r", "-d", "-b", session, "-t", session)


def wait_for(read, ready, limit, description):
    deadline = time.monotonic() + limit
    while (remaining := deadline - time.monotonic()) > 0:
        observed = read(remaining)
        if ready(observed):
            return observed
        time.sleep(min(0.1, max(0, deadline - time.monotonic())))
    raise TimeoutError(f"did not observe {description} within {limit} seconds")


def settle(read, *, allow_redraw=False):
    previous, since = None, time.monotonic()

    def unchanged(screen):
        nonlocal previous, since
        if screen != previous:
            previous, since = screen, time.monotonic()
        return time.monotonic() - since >= 1

    try:
        wait_for(read, unchanged, 10, "a stable screen")
    except (TimeoutError, subprocess.TimeoutExpired):
        # Some ready programs animate indefinitely. Replay compares the final snapshot with the bytes.
        if not allow_redraw or previous is None:
            raise


def recipe_command(recording, program, scenario):
    if program in {"vim", "nvim", "nano", "emacs", "less"}:
        text = recipes.LONG if scenario in {"open", "view"} else ""
        file = f"{recording.scratch}/" + ("long.txt" if text else "notes.txt")
        contents = text + "\n" if text else ""
        recording.run(
            f"printf %s {shlex.quote(contents)} > {shlex.quote(file)}"
        )
        flags = {"vim": ["-N", "-n"], "nvim": ["-n"]}.get(program, [])
        return [program, *flags, file]
    return [program, "-i"] if program in {"bash", "zsh"} else [program]


def capture_fixture(args, recipe, steps, expect, ready):
    recording = Recording(args.container)
    client = None
    try:
        launch = args.command or recipe_command(
            recording, recipe, args.scenario
        )
        probe = args.version_command or [launch[0], "--version"]
        version = program_version(recording.run, probe)
        tmux_release = tmux_version(recording.run)
        start = f"stty -echo; read _; stty echo; exec {shlex.join(launch)}"
        recording.tmux(
            "new-session",
            "-d",
            "-s",
            "fixture",
            "-x",
            str(args.width),
            "-y",
            str(args.height),
            start,
        )
        # Match the app's read-only control client, including the default colors it reports to tmux.
        client = recording.attach()
        wait_for(
            lambda remaining: recording.tmux(
                "list-clients",
                "-F",
                "#{client_control_mode}",
                timeout=remaining,
            ),
            lambda clients: "1" in clients.split(),
            5,
            "an attached control client",
        )
        start_capture(recording.tmux, "fixture", recording.raw)
        wait_for(
            recording.screen, ready.search, 30, "the program's ready screen"
        )

        def settle_screen():
            settle(recording.screen, allow_redraw=recipe is not None)

        settle_screen()
        command, title = (
            recording.tmux(
                "display",
                "-p",
                "-t",
                "fixture",
                "#{pane_current_command}\t#{pane_title}",
            )
            .rstrip("\n")
            .split("\t", 1)
        )

        def send(step):
            send_step(
                recording.tmux, recording.run, recording.server, "fixture", step
            )

        if recipe:

            def wait_for_screen(pattern):
                wait_for(
                    recording.screen,
                    re.compile(pattern, re.M).search,
                    30,
                    f"/{pattern}/",
                )

            steps = recipes.play(
                recipe, args.scenario, send, settle_screen, wait_for_screen
            )
            settle_screen()
        else:
            for step in steps:
                send(step)
                settle_screen()
        capture = finish_capture(
            recording.tmux, recording.run, "fixture", recording.raw
        )
        write_fixture(
            args.out,
            args.program,
            args.scenario,
            args.width,
            args.height,
            command,
            title,
            steps,
            expect,
            capture,
            version,
            tmux_release,
        )
    finally:
        try:
            recording.close()
        finally:
            if client is not None:
                client.stdin.close()
                try:
                    client.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    client.kill()
                    client.wait(timeout=5)


def scenario(steps_text, expect_text):
    steps, expect = json.loads(steps_text), json.loads(expect_text)
    if not isinstance(steps, list):
        raise ValueError("steps must be a JSON array")
    for step in steps:
        if not isinstance(step, dict):
            raise ValueError("each step must be an object")
        names = step.keys() & {"keys", "text", "paste"}
        if len(names) != 1:
            raise ValueError(
                "each step must specify exactly one of keys, text, or paste"
            )
        name = names.pop()
        if not isinstance(step[name], str) or not step[name]:
            raise ValueError(f"{name} must be a nonempty string")
        if "repeat" in step and (
            name != "keys"
            or type(step["repeat"]) is not int
            or step["repeat"] < 1
        ):
            raise ValueError(
                "repeat must be a positive integer and applies only to keys"
            )
        if step.keys() - {name, "repeat"}:
            raise ValueError(f"unknown field in {name} step")

    if not isinstance(expect, dict) or not expect.keys() & {
        "input",
        "copy",
        "clipboard",
    }:
        raise ValueError("expect must specify input, copy, or clipboard")
    for name, value in expect.items():
        if name == "input" and value is None:
            continue
        if name == "tail":
            if not isinstance(value, bool) or not isinstance(
                expect.get("input"), str
            ):
                raise ValueError(
                    "tail must be true or false and requires a string input"
                )
        elif name not in {"input", "copy", "clipboard"} or not isinstance(
            value, str
        ):
            raise ValueError(
                "input, copy, and clipboard expectations must be strings, or null input for keys"
            )
    return steps, expect


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--list",
        action="store_true",
        help="list named recipes and their supported widths",
    )
    parser.add_argument(
        "--container",
        help="disposable, offline container with tmux and the program",
    )
    parser.add_argument(
        "--program", help="program command or plugin registry ID"
    )
    parser.add_argument("--scenario", help="fixture scenario name")
    parser.add_argument("--width", type=int, default=recipes.WIDTHS[0])
    parser.add_argument("--height", type=int, default=recipes.HEIGHT)
    parser.add_argument(
        "--version-command",
        help="in-container version probe for a wrapped program (default: PROGRAM --version)",
    )
    parser.add_argument(
        "--ready", help="regular expression matching the program's ready screen"
    )
    parser.add_argument(
        "--steps", help='JSON array of objects with "keys", "text", or "paste"'
    )
    parser.add_argument(
        "--expect",
        help='JSON object with "input", "copy", or "clipboard" expectations',
    )
    parser.add_argument(
        "--out", type=Path, help="fixture JSON path in an existing directory"
    )
    parser.add_argument(
        "command",
        nargs=argparse.REMAINDER,
        help="the installed program and its arguments, after --",
    )
    args = parser.parse_args()
    if args.command[:1] == ["--"]:
        args.command.pop(0)
    if args.list:
        for program, spec in recipes.PROGRAMS.items():
            for case in spec["scenarios"]:
                print(program, case, *recipes.widths(case))
        return 0
    if not all((args.container, args.program, args.scenario, args.out)):
        parser.error(
            "recording requires --container, --program, --scenario and --out"
        )
    if args.width < 1 or args.height < 1:
        parser.error("width and height must be positive")
    if not args.out.parent.is_dir() or args.out.is_dir():
        parser.error("out must name a file in an existing directory")
    try:
        if args.version_command is not None:
            args.version_command = shlex.split(args.version_command)
            if not args.version_command:
                parser.error("--version-command must name a command")
        recipe = None
        if any(
            value is not None for value in (args.ready, args.steps, args.expect)
        ):
            if not (args.ready and args.expect and args.command):
                parser.error(
                    "custom recording requires --ready, --expect and a command after --"
                )
            steps, expect = scenario(args.steps or "[]", args.expect)
            ready = re.compile(args.ready, re.MULTILINE)
        else:
            recipe = "less" if args.program == "pager" else args.program
            spec = recipes.PROGRAMS.get(recipe)
            if not spec or args.scenario not in spec["scenarios"]:
                parser.error("no such named recipe (see --list)")
            if (
                args.width not in recipes.widths(args.scenario)
                or args.height != recipes.HEIGHT
            ):
                parser.error(
                    f"{recipe} {args.scenario}: use a width from --list and height {recipes.HEIGHT}"
                )
            steps, expect = (
                [],
                recipes.expectation(recipe, args.scenario, args.width),
            )
            ready = re.compile(spec["ready"], re.MULTILINE)
    except (ValueError, re.error) as error:
        parser.error(str(error))
    try:
        capture_fixture(args, recipe, steps, expect, ready)
    except (
        ValueError,
        OSError,
        subprocess.SubprocessError,
        RuntimeError,
        re.error,
    ) as error:
        print(f"record fixture {args.program}: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
