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
    run(
        [
            sys.executable,
            "-m",
            "unittest",
            "scripts/macos/test_upload_sentry_symbols.py",
        ]
    )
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

            pkg_dir = ROOT / "target/macos-ci-pkg"
            run(
                [
                    sys.executable,
                    "scripts/macos/package-release.py",
                    "--dev",
                    "--skip-rust",
                    "--skip-dmg",
                    "--output-dir",
                    pkg_dir,
                ]
            )
            version = plist["CFBundleShortVersionString"]
            dsym_zip = pkg_dir / f"tntmux-macos-dev-{version}-dsym.zip"
            app_zip = pkg_dir / f"tntmux-macos-dev-{version}-arm64.zip"
            sums = pkg_dir / "SHA256SUMS.txt"
            for required in (dsym_zip, app_zip, sums):
                if not required.is_file():
                    raise SystemExit(
                        f"ci-test.py: missing packaged artifact {required}"
                    )
            # Validate the real Mach-O dSYM zip using the Sentry symbol upload validator.
            run(
                [
                    sys.executable,
                    "-c",
                    (
                        "import importlib.util, sys; "
                        "s = importlib.util.spec_from_file_location('m', 'scripts/macos/upload-sentry-symbols.py'); "
                        "m = importlib.util.module_from_spec(s); s.loader.exec_module(m); "
                        "res = m.validate_dsym_zip(sys.argv[1]); "
                        "assert len(res) >= 1, res"
                    ),
                    dsym_zip,
                ]
            )


if __name__ == "__main__":
    main()
