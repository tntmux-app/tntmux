"""Require the offline Android sandbox proof to produce a fresh passing JUnit case."""

from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest


CHECK = Path(__file__).with_name("jvm_robolectric.py")
PROJECT = Path("android/build-logic/src/test/fixtures/jvm-robolectric")
CLASS = "com.tntmux.buildlogic.JvmRobolectricTest"
CASE = "bootsThePinnedOfflineSdkWithAndroidxTest"


class JvmRobolectricTest(unittest.TestCase):
    def test_acceptance_command_requires_the_named_case_to_run_again(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            report = (
                root / PROJECT / "build/test-results/test" / f"TEST-{CLASS}.xml"
            )
            report.parent.mkdir(parents=True)
            wrapper = root / "android/gradlew"
            wrapper.write_text(
                '#!/bin/sh\nfor arg do [ "$arg" != --tests ] || exit 0; done\n'
                'if [ -f "$RESULT" ]; then cp "$RESULT" "$REPORT"; fi\n'
                'exit "${SUITE_EXIT:-0}"\n'
            )
            wrapper.chmod(0o755)
            result = root / "result.xml"
            check = root / "scripts/ci" / CHECK.name
            check.parent.mkdir(parents=True)
            check.write_bytes(CHECK.read_bytes())
            env = dict(os.environ, RESULT=str(result), REPORT=str(report))

            def run(suite_exit=0):
                return subprocess.run(
                    [sys.executable, str(check)],
                    capture_output=True,
                    text=True,
                    env=dict(env, SUITE_EXIT=str(suite_exit)),
                    timeout=10,
                )

            def xml(
                method=CASE,
                skipped=0,
                failures=0,
                errors=0,
                detail="",
                siblings="",
            ):
                count = 1 + siblings.count("<testcase ")
                return (
                    f'<testsuite name="{CLASS}" tests="{count}" skipped="{skipped}" failures="{failures}" errors="{errors}">'
                    f'<testcase classname="{CLASS}" name="{method}">{detail}</testcase>{siblings}</testsuite>'
                )

            result.write_text(xml())
            self.assertEqual(0, run().returncode)
            result.write_text(
                xml(
                    skipped=1,
                    siblings=f'<testcase classname="{CLASS}" name="later"><skipped/></testcase>',
                )
            )
            self.assertEqual(0, run().returncode)
            self.assertNotEqual(0, run(suite_exit=1).returncode)
            for receipt in (
                None,
                xml(skipped=1, detail="<skipped/>"),
                xml(method="aDifferentCase"),
                xml(failures=1, detail="<failure/>"),
                xml(errors=1, detail="<error/>"),
                xml(siblings=f'<testcase classname="{CLASS}" name="{CASE}"/>'),
            ):
                with self.subTest(receipt=receipt):
                    report.write_text(xml())
                    if receipt is None:
                        result.unlink()
                    else:
                        result.write_text(receipt)
                    failure = run()
                    self.assertNotEqual(0, failure.returncode)
                    self.assertIn(CASE, failure.stderr)
