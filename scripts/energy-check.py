#!/usr/bin/env python3
"""Collect and read TNTmux's always-on energy instrumentation.

Captures, from an attached phone (adb, USB or wireless):
  * dumpsys activity service ...WorkspaceService --json (the app's ledger);
    when the service is not running, a debuggable build's saved
    files/diagnostics/energy.json via run-as (its salt removed);
  * dumpsys batterystats --history, batterystats for the app and capacity,
    netstats detail, alarm, jobscheduler and power, and the device's UTC offset;
then prints PASS/FLAG per item (docs/energy.md, "What the app records") and the
unplugged screen-off windows from batterystats. Read-only apart from the
optional --reset, which clears the app's counters right after the readout is
saved, using the token that readout printed.

Collect before plugging the phone in (charging can reset batterystats);
wireless adb avoids this.

Usage:
  scripts/energy-check.py [-s SERIAL] [-o DIR] [--package PKG] [--reset]
    -s SERIAL      adb device (default: the only attached device)
    -o DIR         capture directory (default:
                   ${XDG_STATE_HOME:-~/.local/state}/tntmux/energy/<UTC time>)
    --package PKG  Android package ID (default: com.tntmux; pass
                   com.tntmux.dev for local development builds)
    --reset        after saving the readout, clear the app's counters
  ENERGY_CHECK_RETRY_SECONDS (default 2) is the pause between busy retries.
"""

from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time

PROG = Path(sys.argv[0]).name
ROOT = Path(__file__).resolve().parents[1]
PKG = "com.tntmux"
PACKAGE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+")


def service_component(pkg=PKG):
    """Returns the workspace service component for pkg (explicit class when suffixed)."""
    return (
        f"{pkg}/.WorkspaceService"
        if pkg == PKG
        else f"{pkg}/com.tntmux.WorkspaceService"
    )


SERVICE = service_component(PKG)


def die(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def resolve_adb():
    """Returns the adb binary path from ADB, ANDROID_HOME, or PATH."""
    adb = os.environ.get("ADB")
    if not adb:
        android_home = os.environ.get("ANDROID_HOME")
        adb = f"{android_home}/platform-tools/adb" if android_home else "adb"
    if os.path.isfile(adb) and os.access(adb, os.X_OK):
        return adb
    found = shutil.which("adb")
    if not found:
        die("adb not found (set ADB or ANDROID_HOME, or put adb on PATH)")
    return found


def run_adb(adb_bin, serial, *args, check=True, quiet_stderr=False):
    cmd = [adb_bin, *(["-s", serial] if serial else []), *args]
    return subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL if quiet_stderr else None,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=check,
    )


def json_field(path, field):
    text = path.read_text(encoding="utf-8", errors="replace")
    start = text.find("{")
    if start < 0:
        return ""
    value = json.JSONDecoder().raw_decode(text[start:])[0].get(field, "")
    return "" if value is None else str(value)


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    serial = ""
    out_arg = ""
    pkg = PKG
    reset = False

    i = 0
    while i < len(args):
        arg = args[i]
        if arg == "-s":
            if i + 1 >= len(args):
                die("-s needs a serial")
            serial = args[i + 1]
            i += 2
        elif arg == "-o":
            if i + 1 >= len(args):
                die("-o needs a directory")
            out_arg = args[i + 1]
            i += 2
        elif arg == "--package":
            if i + 1 >= len(args):
                die("--package needs a package name")
            pkg = args[i + 1]
            if not PACKAGE_NAME.fullmatch(pkg):
                die(f"invalid --package value: {pkg}")
            i += 2
        elif arg == "--reset":
            reset = True
            i += 1
        elif arg in ("-h", "--help"):
            print(__doc__.strip())
            return 0
        else:
            print(__doc__.strip(), file=sys.stderr)
            return 2

    service = service_component(pkg)

    adb_bin = resolve_adb()
    if (
        run_adb(
            adb_bin, serial, "get-state", check=False, quiet_stderr=True
        ).returncode
        != 0
    ):
        die("no device attached (use -s SERIAL with several)")

    if out_arg:
        out = Path(out_arg)
    else:
        state_home = Path(
            os.environ.get("XDG_STATE_HOME")
            or str(Path.home() / ".local/state")
        )
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
        out = state_home / "tntmux/energy" / stamp
    out.mkdir(parents=True, exist_ok=True)

    retry_seconds = float(os.environ.get("ENERGY_CHECK_RETRY_SECONDS") or "2")
    dump_path = out / "dump.json"

    # The app answers "busy" when its recorder is mid-task; ask again briefly.
    for attempt in (1, 2, 3):
        result = run_adb(
            adb_bin,
            serial,
            "shell",
            "dumpsys",
            "activity",
            "service",
            service,
            "--json",
        )
        dump_path.write_text(result.stdout, encoding="utf-8")
        if "energy: busy" not in result.stdout:
            break
        if attempt == 3:
            die("the app's recorder stayed busy; try again")
        time.sleep(retry_seconds)

    dump_text = dump_path.read_text(encoding="utf-8", errors="replace")
    if '"ledger"' in dump_text:
        if reset:
            token = json_field(dump_path, "resetToken")
            if not token:
                die("--reset: the readout carries no reset token")
            reply = run_adb(
                adb_bin,
                serial,
                "shell",
                "dumpsys",
                "activity",
                "service",
                service,
                "--reset",
                token,
            ).stdout
            if "counters reset" not in reply:
                die(f"--reset refused: {reply.strip()}")
    else:
        saved = run_adb(
            adb_bin,
            serial,
            "shell",
            "run-as",
            pkg,
            "cat",
            "files/diagnostics/energy.json",
            check=False,
            quiet_stderr=True,
        )
        ledger = None
        if saved.returncode == 0:
            try:
                parsed = json.loads(saved.stdout)
                if isinstance(parsed, dict) and "salt" in parsed:
                    parsed.pop("salt")  # the salt never reaches the host
                    ledger = parsed
            except ValueError:
                ledger = None
        if ledger is not None:
            dump_path.write_text(
                json.dumps(
                    {
                        "schema": ledger.get("schema", 1),
                        "live": {},
                        "ledger": ledger,
                    }
                ),
                encoding="utf-8",
            )
            print(
                f"{PROG}: service not running; read the saved ledger (no live state)",
                file=sys.stderr,
            )
            if reset:
                print(
                    f"{PROG}: --reset needs the running service; nothing was reset",
                    file=sys.stderr,
                )
        else:
            die(
                "no readout: the workspace service is not running and the build is not debuggable"
            )

    captures = (
        ("tz.txt", ("shell", "date", "+%z")),
        (
            "batterystats-history.txt",
            ("shell", "dumpsys", "batterystats", "--history"),
        ),
        ("batterystats.txt", ("shell", "dumpsys", "batterystats", pkg)),
        ("netstats.txt", ("shell", "dumpsys", "netstats", "detail")),
        ("alarm.txt", ("shell", "dumpsys", "alarm")),
        ("jobscheduler.txt", ("shell", "dumpsys", "jobscheduler")),
        ("power.txt", ("shell", "dumpsys", "power")),
    )
    for filename, adb_args in captures:
        output = run_adb(adb_bin, serial, *adb_args).stdout
        (out / filename).write_text(output, encoding="utf-8")

    subprocess.run(
        [
            sys.executable,
            str(ROOT / "scripts/energy/energy_check.py"),
            str(out),
        ],
        check=True,
    )
    print(f"{PROG}: capture saved in {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
