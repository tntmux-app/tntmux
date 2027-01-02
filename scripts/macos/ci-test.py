#!/usr/bin/env python3
"""Runs the macOS CI lane checks: Rust VT and desktop FFI tests, plus Swift tests when present."""

from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]


def run(command):
    print("+", " ".join(command), flush=True)
    proc = subprocess.run(command, cwd=ROOT)
    if proc.returncode != 0:
        raise SystemExit(proc.returncode)


def main():
    run(["cargo", "test", "--locked", "-p", "tntmux-vt"])
    run(
        [
            "cargo",
            "test",
            "--locked",
            "-p",
            "tntmux-ffi",
            "--features",
            "desktop",
            "--lib",
        ]
    )
    if sys.platform == "darwin":
        run(["bash", "scripts/macos/gen-bindings.sh"])
        if (ROOT / "macos/Package.swift").is_file():
            run(["swift", "test", "--package-path", "macos"])


if __name__ == "__main__":
    main()
