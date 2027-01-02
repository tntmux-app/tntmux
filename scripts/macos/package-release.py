#!/usr/bin/env python3
"""Packages macOS release or alpha artifacts (`.zip`, `.dmg`, `.dSYM.zip`, and `SHA256SUMS.txt`).

Supports both local ad-hoc alpha builds (`--sign -`, default) and Developer ID
signed plus Apple-notarized release artifacts (`--sign "Developer ID Application: ..."`
with `--notarize-profile <keychain-profile>`).

Compatible with macOS's system Python 3.9 and the Python standard library only.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import plistlib
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
BUILD_APP_SCRIPT = ROOT / "scripts/macos/build-app.py"
NOTICES_FILE = ROOT / "THIRD_PARTY_NOTICES"
LICENSE_FILE = ROOT / "LICENSE"


def run(command, cwd=ROOT, capture=False):
    print("+", " ".join(str(part) for part in command), flush=True)
    proc = subprocess.run(
        [str(part) for part in command],
        cwd=cwd,
        check=False,
        text=True,
        capture_output=capture,
    )
    if proc.returncode != 0:
        if capture:
            if proc.stdout:
                sys.stderr.write(proc.stdout)
            if proc.stderr:
                sys.stderr.write(proc.stderr)
        raise SystemExit(proc.returncode)
    return proc.stdout if capture else ""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def notarize_artifact(artifact_path: Path, profile: str) -> None:
    """Submits `artifact_path` to Apple notarization and fails closed unless Accepted."""
    stdout = run(
        [
            "xcrun",
            "notarytool",
            "submit",
            artifact_path,
            "--keychain-profile",
            profile,
            "--output-format",
            "json",
            "--wait",
        ],
        capture=True,
    )
    try:
        result = json.loads(stdout)
    except json.JSONDecodeError as exc:
        raise SystemExit(
            f"package-release.py: invalid notarytool JSON output: {exc}\n{stdout}"
        ) from exc

    status = result.get("status")
    submission_id = result.get("id", "")
    if status != "Accepted":
        if submission_id:
            log_proc = subprocess.run(
                [
                    "xcrun",
                    "notarytool",
                    "log",
                    submission_id,
                    "--keychain-profile",
                    profile,
                ],
                cwd=ROOT,
                text=True,
                capture_output=True,
                check=False,
            )
            if log_proc.stdout:
                sys.stderr.write(log_proc.stdout)
            if log_proc.stderr:
                sys.stderr.write(log_proc.stderr)
        raise SystemExit(
            f"package-release.py: notarization failed for {artifact_path.name} "
            f"(status={status!r}, id={submission_id!r})"
        )


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--release",
        action="store_true",
        help="Package TNTmux.app (com.tntmux, default).",
    )
    mode.add_argument(
        "--dev",
        action="store_true",
        help="Package TNTmux Dev.app (com.tntmux.dev).",
    )
    parser.add_argument(
        "--skip-rust",
        action="store_true",
        help="Reuse existing macos/Generated bindings when invoking build-app.py.",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=ROOT / "target/macos/release",
        help="Directory where packaged artifacts are written.",
    )
    parser.add_argument(
        "--sign",
        default="-",
        help="codesign identity (default '-' ad-hoc; pass Developer ID for distribution).",
    )
    parser.add_argument(
        "--notarize-profile",
        default="",
        help=(
            "Optional xcrun notarytool keychain profile for Apple notarization "
            "and stapling (requires a non-ad-hoc Developer ID --sign identity)."
        ),
    )
    parser.add_argument(
        "--sentry-dsn",
        default=os.environ.get("TNTMUX_SENTRY_DSN", ""),
        help="Optional Sentry DSN injected into Info.plist (default: TNTMUX_SENTRY_DSN).",
    )
    parser.add_argument(
        "--skip-dmg",
        action="store_true",
        help="Skip .dmg creation (emit .zip, -dsym.zip, and SHA256SUMS.txt only).",
    )
    return parser.parse_args()


def main():
    if sys.platform != "darwin":
        print(
            "package-release.py: macOS release packaging requires macOS",
            file=sys.stderr,
        )
        raise SystemExit(1)

    args = parse_args()
    release = not args.dev
    notarize_profile = args.notarize_profile.strip()
    if notarize_profile and args.sign in ("-", "none", ""):
        raise SystemExit(
            "package-release.py: --notarize-profile requires a Developer ID --sign identity"
        )

    out_dir = args.output_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="tntmux-macos-pkg-") as tmp:
        stage = Path(tmp)
        app_stage = stage / "app"
        app_stage.mkdir()

        build_cmd = [
            sys.executable,
            str(BUILD_APP_SCRIPT),
            "--release" if release else "--dev",
            "--output-dir",
            str(app_stage),
            "--sign",
            args.sign,
        ]
        if args.skip_rust:
            build_cmd.append("--skip-rust")
        if args.sentry_dsn.strip():
            build_cmd.extend(["--sentry-dsn", args.sentry_dsn.strip()])
        run(build_cmd)

        app_name = "TNTmux.app" if release else "TNTmux Dev.app"
        app_bundle = app_stage / app_name
        if not app_bundle.is_dir():
            raise SystemExit(f"package-release.py: missing {app_bundle}")

        with open(app_bundle / "Contents/Info.plist", "rb") as handle:
            plist = plistlib.load(handle)
        version = plist["CFBundleShortVersionString"]
        display_name = plist["CFBundleDisplayName"]
        prefix = "tntmux-macos" if release else "tntmux-macos-dev"

        # Extract external .dSYM bundle from the Mach-O executable and archive it.
        dsym_bundle = stage / f"{app_name}.dSYM"
        run(
            [
                "dsymutil",
                app_bundle / "Contents/MacOS/TNTmux",
                "-o",
                dsym_bundle,
            ]
        )
        dsym_zip = out_dir / f"{prefix}-{version}-dsym.zip"
        if dsym_zip.exists():
            dsym_zip.unlink()
        # Archive .dSYM without resource forks so no __MACOSX AppleDouble entries appear.
        run(
            [
                "ditto",
                "-c",
                "-k",
                "--norsrc",
                "--keepParent",
                dsym_bundle,
                dsym_zip,
            ]
        )

        # Archive the .app bundle as a .zip (used both for notarization and direct download).
        app_zip = out_dir / f"{prefix}-{version}-arm64.zip"
        if app_zip.exists():
            app_zip.unlink()
        run(
            [
                "ditto",
                "-c",
                "-k",
                "--sequesterRsrc",
                "--keepParent",
                app_bundle,
                app_zip,
            ]
        )

        if notarize_profile:
            notarize_artifact(app_zip, notarize_profile)
            run(["xcrun", "stapler", "staple", app_bundle])
            # Re-pack the zip so direct zip downloads include the stapled ticket.
            app_zip.unlink()
            run(
                [
                    "ditto",
                    "-c",
                    "-k",
                    "--sequesterRsrc",
                    "--keepParent",
                    app_bundle,
                    app_zip,
                ]
            )

        artifacts = [app_zip, dsym_zip]

        if not args.skip_dmg:
            dmg_stage = stage / "dmg"
            dmg_stage.mkdir()
            shutil.copytree(app_bundle, dmg_stage / app_name, symlinks=True)
            os.symlink("/Applications", dmg_stage / "Applications")
            shutil.copy2(NOTICES_FILE, dmg_stage / "THIRD_PARTY_NOTICES.txt")
            shutil.copy2(LICENSE_FILE, dmg_stage / "LICENSE.txt")

            dmg_path = out_dir / f"{prefix}-{version}-arm64.dmg"
            if dmg_path.exists():
                dmg_path.unlink()
            run(
                [
                    "hdiutil",
                    "create",
                    "-volname",
                    display_name,
                    "-srcfolder",
                    dmg_stage,
                    "-ov",
                    "-format",
                    "UDZO",
                    dmg_path,
                ]
            )
            if args.sign not in ("-", "none", ""):
                run(
                    [
                        "codesign",
                        "--force",
                        "--sign",
                        args.sign,
                        "--timestamp",
                        dmg_path,
                    ]
                )
            if notarize_profile:
                notarize_artifact(dmg_path, notarize_profile)
                run(["xcrun", "stapler", "staple", dmg_path])
            artifacts.insert(0, dmg_path)

        sums_lines = [
            f"{sha256_file(artifact)}  {artifact.name}"
            for artifact in artifacts
        ]
        sums_path = out_dir / "SHA256SUMS.txt"
        sums_path.write_text("\n".join(sums_lines) + "\n", encoding="utf-8")

        print(
            f"package-release.py: wrote {len(artifacts)} artifact(s) to {out_dir}"
        )
        for line in sums_lines:
            print(" ", line)


if __name__ == "__main__":
    raise SystemExit(main())
