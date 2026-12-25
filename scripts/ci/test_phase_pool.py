import contextlib
import errno
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import measure
import phase_pool


class PhasePoolTests(unittest.TestCase):
    def setUp(self):
        isolation = patch.dict(
            os.environ,
            {
                "TNTMUX_CI_PARENT": "",
                "TNTMUX_CI_RUN_DIR": "",
                "GITHUB_STEP_SUMMARY": "",
            },
        )
        isolation.start()
        self.addCleanup(isolation.stop)

    def test_independent_phases_really_overlap_and_are_complete(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "phases").mkdir()
            measure.write_json(
                root / "run.json",
                {
                    "schema_version": 1,
                    "source_commit": "fixture",
                    "started_monotonic_ns": measure.time.monotonic_ns(),
                    "inventory": {"phases": ["one", "two"]},
                    "queue_seconds": None,
                    "admission_seconds": None,
                },
            )
            commands = {}
            for own, other in (("one", "two"), ("two", "one")):
                # A serial executor cannot complete this handshake. No timing
                # speed assertion: load cannot turn correct overlap into failure.
                code = (
                    "from pathlib import Path; import time; "
                    f"Path({str(root / own)!r}).touch(); "
                    f"other=Path({str(root / other)!r}); "
                    "deadline=time.monotonic()+5\n"
                    "while not other.exists():\n"
                    " if time.monotonic()>deadline: raise SystemExit(9)\n"
                    " time.sleep(.01)\n"
                )
                commands[own] = [sys.executable, "-c", code]
            self.assertEqual(
                0, phase_pool.run(root, ["one", "two"], commands, 2)
            )
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, measure.summarize(root))
            summary = json.loads((root / "summary.json").read_text())
            self.assertGreater(summary["top_level_overlap_seconds"], 0)
            self.assertGreater(summary["unattributed_gap_seconds"], 0)

    def test_failure_cancels_owned_group_without_signalling_foreign_process(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "phases").mkdir()
            marker, cleaned = root / "ready", root / "cleaned"
            child = (
                "from pathlib import Path; import signal,sys,time; "
                f"signal.signal(signal.SIGTERM,lambda *_:(Path({str(cleaned)!r}).touch(),sys.exit(0))); "
                f"Path({str(marker)!r}).touch(); time.sleep(20)"
            )
            failure = (
                "from pathlib import Path; import time\n"
                f"while not Path({str(marker)!r}).exists(): time.sleep(.01)\n"
                "raise SystemExit(7)"
            )
            foreign = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(20)"]
            )
            try:
                commands = {
                    "work": [sys.executable, "-c", child],
                    "failure": [sys.executable, "-c", failure],
                }
                self.assertEqual(
                    7, phase_pool.run(root, ["work", "failure"], commands, 2)
                )
                self.assertTrue(cleaned.exists())
                self.assertIsNone(foreign.poll())
                records = {
                    json.loads(p.read_text())["id"]: json.loads(p.read_text())
                    for p in (root / "phases").glob("*.json")
                }
                self.assertEqual("interrupted", records["work"]["status"])
                self.assertEqual(7, records["failure"]["exit_code"])
            finally:
                foreign.terminate()
                foreign.wait()

    def test_launch_failure_allows_owner_to_reap_detached_child_and_reraises(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "phases").mkdir()
            ready, cleaned, joined = (
                root / "ready",
                root / "cleaned",
                root / "joined",
            )
            owner_ready, child_pid = root / "owner-ready", root / "child-pid"
            child = (
                "from pathlib import Path; import signal,sys,time; "
                f"signal.signal(signal.SIGTERM,lambda *_:(Path({str(cleaned)!r}).touch(),sys.exit(0))); "
                f"Path({str(ready)!r}).touch(); time.sleep(20)"
            )
            # The owner, not the pool's process-group signal, must clean this
            # setsid child. This models the existing JVM ownership contract.
            owner = (
                "import subprocess,signal,sys,time; from pathlib import Path\n"
                f"child=subprocess.Popen([sys.executable,'-c',{child!r}],start_new_session=True)\n"
                f"Path({str(child_pid)!r}).write_text(str(child.pid))\n"
                "stopped=[]\n"
                "signal.signal(signal.SIGTERM,lambda *_:stopped.append(True))\n"
                f"Path({str(owner_ready)!r}).touch()\n"
                "while not stopped: time.sleep(.01)\n"
                "child.terminate(); child.wait(timeout=5)\n"
                f"Path({str(joined)!r}).touch()\n"
            )
            popen = subprocess.Popen
            launched = []
            error = OSError(errno.EAGAIN, "fixture resource exhaustion")

            def launch(*args, **kwargs):
                if launched:
                    deadline = time.monotonic() + 5
                    while (
                        not (ready.exists() and owner_ready.exists())
                        and time.monotonic() < deadline
                    ):
                        time.sleep(0.01)
                    self.assertTrue(
                        ready.exists() and owner_ready.exists(),
                        "owner and child must be ready before injected launch failure",
                    )
                    raise error
                process = popen(*args, **kwargs)
                launched.append(process)
                return process

            commands = {
                "owner": [sys.executable, "-c", owner],
                "sibling": [sys.executable, "-c", "pass"],
            }
            previous_handler = signal.getsignal(signal.SIGTERM)
            try:
                with patch.object(
                    phase_pool.subprocess, "Popen", side_effect=launch
                ):
                    with self.assertRaises(OSError) as raised:
                        phase_pool.run(root, ["owner", "sibling"], commands, 2)
                self.assertIs(error, raised.exception)
                self.assertTrue(cleaned.exists())
                self.assertTrue(
                    joined.exists()
                )  # wait() completed; no detached child remains.
                self.assertIsNotNone(launched[0].poll())
                self.assertEqual(
                    previous_handler, signal.getsignal(signal.SIGTERM)
                )
            finally:
                # Even a regression in the fixture must not strand its child.
                if not joined.exists() and child_pid.exists():
                    try:
                        os.kill(int(child_pid.read_text()), signal.SIGKILL)
                    except ProcessLookupError:
                        pass


if __name__ == "__main__":
    unittest.main()
