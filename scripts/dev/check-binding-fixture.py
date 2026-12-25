#!/usr/bin/env python3
"""Prove lazy binding visibility, inherited API exports and Android component scopes."""

import argparse
import os
from pathlib import Path
import subprocess
import time


ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "android/build-logic/src/test/fixtures/binding-consumers"


def run(command, expected=()):
    started = time.monotonic()
    result = subprocess.run(
        command,
        cwd=ROOT,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=600,
        check=False,
    )
    print(result.stdout, end="", flush=True)
    print(
        f"binding fixture: {command[-1]} took {time.monotonic() - started:.2f} s",
        flush=True,
    )
    if not expected:
        if result.returncode:
            raise SystemExit(result.returncode)
    elif not result.returncode or any(
        message not in result.stdout for message in expected
    ):
        raise SystemExit(
            "Expected each binding check to fail with its own diagnostic"
        )
    return result.stdout


def check_scopes(command):
    output = run(command)
    lines = set(output.splitlines())
    preview = "> Task :preview:compilePreviewJava"
    if not lines.intersection(
        {preview, f"{preview} UP-TO-DATE", f"{preview} FROM-CACHE"}
    ):
        raise SystemExit(
            "The preview Java compile did not run or reuse a valid result"
        )
    for module in (
        "androidMain",
        "androidUnit",
        "androidDevice",
        "androidFixtures",
    ):
        if f"> Task :{module}:checkBindingConsumers" not in lines:
            raise SystemExit(
                f"The binding consumer check did not run for :{module}"
            )
    return output


def main(argv=None):
    argparse.ArgumentParser(description=__doc__).parse_args(argv)
    command = [
        str(ROOT / "android/gradlew"),
        "-p",
        str(FIXTURE),
        "--console=plain",
        "--no-daemon",
        "--max-workers=1",
        "--configuration-cache",
    ]
    # Check the preview before a separate invocation realizes its JavaCompile classpath.
    run(
        [
            *command,
            "--continue",
            ":preview:checkBindingConsumers",
            ":api:checkBindingConsumers",
            ":androidApi:checkBindingConsumers",
        ],
        expected=(
            ":preview:previewCompileClasspath cannot declare :ffi",
            ":api exports :ffi through [apiElements]",
            ":androidApi exports :ffi through [debugApiElements]",
        ),
    )
    positive = [
        *command,
        ":preview:compilePreviewJava",
        ":verifyBindingConsumers",
    ]
    check_scopes(positive)
    javap = (
        str(Path(os.environ["JAVA_HOME"]) / "bin/javap")
        if "JAVA_HOME" in os.environ
        else "javap"
    )
    bytecode = run(
        [
            javap,
            "-classpath",
            str(FIXTURE / "preview/build/classes/preview"),
            "-c",
            "demo.consumer.Preview",
        ]
    )
    if "demo/ffi/Binding.server" not in bytecode:
        raise SystemExit("The compiled preview does not call the binding")
    if "Configuration cache entry reused." not in check_scopes(positive):
        raise SystemExit(
            "The Android component checks did not reuse the configuration cache"
        )


if __name__ == "__main__":
    main()
