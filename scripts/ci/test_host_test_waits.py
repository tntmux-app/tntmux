"""Host tests wait on conditions, not on the clock.

A real-time Thread.sleep makes a test slower on every run and flaky under load, and advancing
Compose's frame clock renders every frame of the wait. New ones need a reviewed allowance below,
with the reason no condition can stand in for them.
"""

from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from android_sources import module_source, source_paths

ROOT = Path(__file__).resolve().parents[2]
# Real-time waits, and advances of Compose's frame clock (every frame of the wait renders).
PATTERNS = {
    "sleep": r"Thread\.sleep\(",
    "blocking delay": r"runBlocking\s*\{\s*delay\(",
    # Fully qualified, as the host tests write a real-time delay outside runTest's virtual time.
    "real-time delay": r"kotlinx\.coroutines\.delay\(",
    "frame clock": r"mainClock\.advanceTime(By|ByFrame|Until)\(",
    # TerminalEngineRenderingTest's one helper for its real-time waits: its declaration and each call.
    "snapshot pacing": r"waitOnSnapshotPacing\(",
}
ALLOWED = {
    # waitOnSnapshotPacing, the one wait on termlib's snapshot thread, which runs on real time
    # (System.nanoTime) and no test clock drives.
    (
        "android/app/src/test/kotlin/com/tntmux/TerminalEngineRenderingTest.kt",
        "sleep",
    ): 1,
    # Its 9 calls, which order writes against termlib's real-time beat or wait out its snapshot
    # thread before a test checks that a stopped or released terminal published nothing.
    (
        "android/app/src/test/kotlin/com/tntmux/TerminalEngineRenderingTest.kt",
        "snapshot pacing",
    ): 10,
    # awaitCollection polls its condition every 1 ms within a 2 s withTimeout: a condition wait.
    (
        "android/app/src/test/kotlin/com/tntmux/WorkspaceServiceTest.kt",
        "real-time delay",
    ): 1,
}


def host_waits(root):
    found = {}
    for name in source_paths(root):
        source = module_source(name)
        if not source or not name.endswith(".kt"):
            continue
        module, parts = source
        source_set = parts[:2]
        shared_helper = module == "android/core/testing" and source_set == (
            "main",
            "kotlin",
        )
        if (
            source_set not in {("test", "kotlin"), ("testFixtures", "kotlin")}
            and not shared_helper
        ):
            continue
        text = (root / name).read_text()
        for kind, pattern in PATTERNS.items():
            count = len(re.findall(pattern, text))
            if count:
                found[(name, kind)] = count
    return found


class HostTestWaits(unittest.TestCase):
    def test_host_tests_wait_on_conditions_not_the_clock(self):
        # Exact counts: a new wait fails here, and so does a removed one until its allowance goes.
        self.assertEqual(ALLOWED, host_waits(ROOT))

    def test_shared_host_fixtures_are_scanned(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            fixtures = (
                "android/core/testing/src/testFixtures/kotlin/Fixture.kt",
                "android/core/testing/src/main/kotlin/Fixture.kt",
            )
            production = "android/core/model/src/main/kotlin/Production.kt"
            for name in (*fixtures, production):
                path = root / name
                path.parent.mkdir(parents=True)
                path.write_text(
                    "fun pause() { Thread.sleep(1) }\nsuspend fun wait() { kotlinx.coroutines.delay(1) }\n"
                )
            expected = {
                (fixture, kind): 1
                for fixture in fixtures
                for kind in ("sleep", "real-time delay")
            }
            self.assertEqual(expected, host_waits(root))


if __name__ == "__main__":
    unittest.main()
