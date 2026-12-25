"""Run the stand-alone JVM fixture and require its named API 37 AndroidX Test case to pass."""

import argparse
from pathlib import Path
import subprocess
import sys
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[2]
PROJECT = ROOT / "android/build-logic/src/test/fixtures/jvm-robolectric"
SUITE = "com.tntmux.buildlogic.JvmRobolectricTest"
CASE = "bootsThePinnedOfflineSdkWithAndroidxTest"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--offline",
        action="store_true",
        help="use Gradle's cached dependencies",
    )
    args = parser.parse_args()
    report = PROJECT / "build/test-results/test" / f"TEST-{SUITE}.xml"
    report.unlink(missing_ok=True)
    subprocess.run(
        [
            str(ROOT / "android/gradlew"),
            "-p",
            str(PROJECT),
            "--console=plain",
            "--no-daemon",
            "--max-workers=1",
            "--no-build-cache",
            *(["--offline"] if args.offline else []),
            ":test",
            "--rerun",
        ],
        check=True,
        timeout=540,
    )
    if report.is_file():
        suite = ElementTree.parse(report).getroot()
        matches = [
            case
            for case in suite.findall("testcase")
            if case.get("classname") == SUITE and case.get("name") == CASE
        ]
        if (
            suite.tag == "testsuite"
            and suite.get("name") == SUITE
            and all(suite.get(count) == "0" for count in ("failures", "errors"))
            and len(matches) == 1
            and all(
                matches[0].find(status) is None
                for status in ("skipped", "failure", "error")
            )
        ):
            print(f"Passed {SUITE}.{CASE}")
            return
    raise SystemExit(
        f"Expected a fresh, passing JUnit result for {SUITE}.{CASE} in {report}"
    )


if __name__ == "__main__":
    try:
        main()
    except (
        OSError,
        ElementTree.ParseError,
        subprocess.SubprocessError,
    ) as error:
        raise SystemExit(f"{SUITE}.{CASE}: {error}")
