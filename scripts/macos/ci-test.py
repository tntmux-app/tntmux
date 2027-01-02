#!/usr/bin/env python3
"""Runs the macOS CI lane checks: Rust VT and desktop FFI tests, Swift tests, and .app packaging."""

from pathlib import Path
import plistlib
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]


def run(command):
    print("+", " ".join(str(part) for part in command), flush=True)
    proc = subprocess.run([str(part) for part in command], cwd=ROOT)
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
            out_dir = ROOT / "target/macos-ci-app"
            run(
                [
                    sys.executable,
                    "scripts/macos/build-app.py",
                    "--dev",
                    "--skip-rust",
                    "--output-dir",
                    out_dir,
                ]
            )
            plist_path = out_dir / "TNTmux Dev.app/Contents/Info.plist"
            with open(plist_path, "rb") as handle:
                plist = plistlib.load(handle)
            if plist.get("CFBundleIdentifier") != "com.tntmux.dev":
                raise SystemExit(
                    f"ci-test.py: unexpected CFBundleIdentifier {plist.get('CFBundleIdentifier')!r}"
                )
            for required in (
                out_dir / "TNTmux Dev.app/Contents/MacOS/TNTmux",
                out_dir / "TNTmux Dev.app/Contents/Resources/AppIcon.icns",
                out_dir
                / "TNTmux Dev.app/Contents/Resources/THIRD_PARTY_NOTICES.txt",
            ):
                if not required.is_file():
                    raise SystemExit(
                        f"ci-test.py: missing bundle artifact {required}"
                    )


if __name__ == "__main__":
    main()
