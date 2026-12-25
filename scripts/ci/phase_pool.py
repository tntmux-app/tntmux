"""Bounded independent checks; each wrapper owns one cancellable process group."""

import os
from pathlib import Path
import signal
import subprocess
import sys
import time

# The single-use Gradle daemon handles client disconnects. Give phases time to clean up before
# killing process groups that remain. The runner may separately escalate cancellation.
CANCEL_GRACE_SECONDS = 15


def run(directory, phases, commands, workers):
    if workers < 1:
        raise ValueError("phase pool needs at least one worker")
    pending = iter(phases)
    running = []
    result = 0
    cancelled = []
    handlers = {}
    deadline = None

    def stop(signum, _frame):
        cancelled.append(signum)

    def send(process, signum):
        try:
            os.killpg(process.pid, signum)
        except ProcessLookupError:
            pass

    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        handlers[sig] = signal.signal(sig, stop)
    env = dict(
        os.environ, TNTMUX_CI_RUN_DIR=str(directory), TNTMUX_CI_PHASE_GROUP="1"
    )
    env.pop("TNTMUX_CI_PARENT", None)
    try:
        while True:
            if cancelled:
                result = 128 + cancelled[0]
            if result and deadline is None:
                deadline = time.monotonic() + CANCEL_GRACE_SECONDS
                for process in running:
                    send(process, signal.SIGTERM)
            if not result:
                while len(running) < workers:
                    phase = next(pending, None)
                    if phase is None:
                        break
                    print("Starting independent check: " + phase, flush=True)
                    running.append(
                        subprocess.Popen(
                            [
                                sys.executable,
                                str(Path(__file__).with_name("measure.py")),
                                "run",
                                phase,
                                "--",
                                *commands[phase],
                            ],
                            env=env,
                            start_new_session=True,
                        )
                    )
            if not running:
                break
            for process in list(running):
                code = process.poll()
                if code is not None:
                    running.remove(process)
                    if code and not result:
                        result = 128 - code if code < 0 else code
            if deadline is not None and time.monotonic() >= deadline:
                for process in running:
                    send(process, signal.SIGKILL)
            time.sleep(0.01)
    finally:
        # A sibling launch/resource failure must give nested owners the same
        # chance to reap detached descendants as an ordinary phase failure.
        # Keep the original exception; cleanup is not a successful pool result.
        try:
            if running:
                cleanup_deadline = (
                    deadline or time.monotonic() + CANCEL_GRACE_SECONDS
                )
                for process in running:
                    send(process, signal.SIGTERM)
                while (
                    any(process.poll() is None for process in running)
                    and time.monotonic() < cleanup_deadline
                ):
                    time.sleep(0.01)
                for process in running:
                    if process.poll() is None:
                        send(process, signal.SIGKILL)
                    process.wait()
        finally:
            for sig, handler in handlers.items():
                signal.signal(sig, handler)
    return result
