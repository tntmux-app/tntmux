#!/usr/bin/env python3
"""Draft a GitHub release of the unsigned distribution APK (docs/releasing.md).

At the current commit, which must be clean and on origin/main's first-parent
history (keep NOTES outside the tree), builds with build-apk.py --distribution
and creates a draft release vX.Y.Z (version.properties) on that commit: the APK
as tntmux-X.Y.Z-unsigned.apk beside THIRD_PARTY_NOTICES.txt, R8's mapping for
the build as tntmux-X.Y.Z-mapping.txt, and AGP's native debug symbols archive as
tntmux-X.Y.Z-native-debug-symbols.zip, with NOTES (Markdown) followed by a
trailer giving the APK's SHA-256, its version code, and the commit.

Pass `--upload-sentry` to upload the native debug symbols archive to Sentry
after creating the draft release (requires `TNTMUX_SENTRY_DSN`).

Usage:
  scripts/android/draft-release.py [--upload-sentry] NOTES.md
"""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]
# sign-release.py rewrites what follows this line.
MARKER = "<!-- signing -->"


def die(message, code=1):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(code)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_distribution_version():
    """Reads versionName and versionCode via `scripts/android/version.sh`."""
    proc = subprocess.run(
        [
            "bash",
            "-c",
            'set -euo pipefail; source "$1"; '
            'name=$(tntmux_version_name "$2"); '
            'code=$(tntmux_version_code "$2"); '
            'printf "%s\\n%s\\n" "$name" "$code"',
            "version",
            str(SRC_ROOT / "scripts/android/version.sh"),
            str(SRC_ROOT),
        ],
        stdout=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        raise SystemExit(proc.returncode)
    lines = proc.stdout.splitlines()
    if len(lines) != 2 or not all(lines):
        die(
            "could not read distribution version from scripts/android/version.sh"
        )
    return lines[0], lines[1]


def parse_args(argv):
    """Parses command-line arguments."""
    parser = argparse.ArgumentParser(
        prog=PROG,
        description=__doc__.strip(),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "--upload-sentry",
        action="store_true",
        help=(
            "upload native debug symbols to Sentry after creating the draft "
            "release (requires TNTMUX_SENTRY_DSN)"
        ),
    )
    parser.add_argument(
        "notes_file",
        metavar="NOTES.md",
        help="Markdown release notes file outside the repository tree",
    )
    return parser.parse_args(argv)


def main(argv=None):
    parsed = parse_args(sys.argv[1:] if argv is None else argv)
    notes_path = Path(parsed.notes_file)
    if not notes_path.is_file():
        print(f"usage: {PROG} [--upload-sentry] NOTES.md", file=sys.stderr)
        return 2

    sentry_dsn = os.environ.get("TNTMUX_SENTRY_DSN", "").strip()
    if parsed.upload_sentry and not sentry_dsn:
        die(
            "--upload-sentry requires TNTMUX_SENTRY_DSN to be set "
            "(crash reporting is off when TNTMUX_SENTRY_DSN is unset)"
        )

    notes = notes_path.read_text(encoding="utf-8")
    if MARKER in notes.splitlines():
        die(
            f"NOTES may not contain the line {MARKER}, which marks the signing trailer"
        )

    # gh finds the repository from the working directory.
    os.chdir(SRC_ROOT)
    subprocess.run(["git", "fetch", "-q", "origin", "main"], check=True)
    commit = subprocess.check_output(
        ["git", "rev-parse", "HEAD"], text=True
    ).strip()
    first_parents = subprocess.check_output(
        ["git", "rev-list", "--first-parent", "origin/main"], text=True
    ).splitlines()
    if commit not in first_parents:
        die("release only commits on origin/main's first-parent history")

    version, code = read_distribution_version()

    # Check every release precondition before running the build.
    if (
        subprocess.run(
            ["gh", "auth", "status"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ).returncode
        != 0
    ):
        die("gh is not signed in")

    if (
        subprocess.run(
            ["gh", "release", "view", f"v{version}"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ).returncode
        == 0
    ):
        die(
            f"release v{version} already exists (a draft, perhaps); "
            "delete it, or raise version.properties"
        )

    # A tag left by a deleted release holds the release to its own commit,
    # whatever --target says.
    tag_check = subprocess.run(
        [
            "git",
            "ls-remote",
            "--exit-code",
            "--tags",
            "origin",
            f"refs/tags/v{version}",
        ],
        stdout=subprocess.DEVNULL,
    )
    if tag_check.returncode == 0:
        die(f"tag v{version} exists already; raise version.properties")
    if tag_check.returncode != 2:
        die("could not list origin's tags")

    notices_check = subprocess.run(
        [
            sys.executable,
            str(SRC_ROOT / "scripts/ci/third_party_notices.py"),
            "--check",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if notices_check.returncode != 0:
        die(notices_check.stdout.strip())

    crash_reporting = (
        "on (TNTMUX_SENTRY_DSN set)"
        if sentry_dsn
        else "off (TNTMUX_SENTRY_DSN unset)"
    )
    print(f"{PROG}: crash reporting {crash_reporting}.", file=sys.stderr)

    apk_path = Path(
        subprocess.check_output(
            [
                sys.executable,
                str(SRC_ROOT / "scripts/android/build-apk.py"),
                "--distribution",
            ],
            text=True,
        ).strip()
    )

    with tempfile.TemporaryDirectory() as out_str:
        out = Path(out_str)
        unsigned = f"tntmux-{version}-unsigned.apk"
        shutil.copy2(apk_path, out / unsigned)
        shutil.copy2(
            SRC_ROOT / "THIRD_PARTY_NOTICES", out / "THIRD_PARTY_NOTICES.txt"
        )
        # R8 renumbers stack trace lines; retrace reads them with this mapping.
        mapping = f"tntmux-{version}-mapping.txt"
        shutil.copy2(
            SRC_ROOT / "android/app/build/outputs/mapping/release/mapping.txt",
            out / mapping,
        )
        # AGP strips native libraries inside the APK and packages their symbols here.
        native_symbols = f"tntmux-{version}-native-debug-symbols.zip"
        native_symbols_src = (
            SRC_ROOT
            / "android/app/build/outputs/native-debug-symbols/release/native-debug-symbols.zip"
        )
        if not native_symbols_src.is_file():
            die(
                f"release build produced no native debug symbols at {native_symbols_src}"
            )
        with zipfile.ZipFile(native_symbols_src) as archive:
            if not archive.namelist():
                die(
                    f"native debug symbols archive is empty: {native_symbols_src}"
                )
        shutil.copy2(native_symbols_src, out / native_symbols)
        apk_sha256 = sha256_file(out / unsigned)

        # sign-release.py replaces the "Unsigned APK" line with the signed APK's
        # SHA-256 and the signing certificate's fingerprint.
        notes_body = (
            f"{notes.rstrip(chr(10))}\n\n"
            f"{MARKER}\n"
            "---\n\n"
            f"- Unsigned APK SHA-256: `{apk_sha256}`. Not yet signed: sign it "
            f"with `scripts/android/sign-release.py v{version}` before publishing.\n"
            f"- Version code: {code}\n"
            "- THIRD_PARTY_NOTICES.txt lists the third-party software in the "
            "APK, with its licenses.\n"
            f"- Built from `{commit}`. Install over an earlier TNTmux release "
            "to keep your hosts and tiles; see docs/releasing.md for installing "
            "over a development build.\n"
        )
        notes_file = out / "notes.md"
        notes_file.write_text(notes_body, encoding="utf-8")

        subprocess.run(
            [
                "gh",
                "release",
                "create",
                f"v{version}",
                "--draft",
                "--target",
                commit,
                "--title",
                f"TNTmux {version}",
                "--notes-file",
                str(notes_file),
                str(out / unsigned),
                str(out / "THIRD_PARTY_NOTICES.txt"),
                str(out / mapping),
                str(out / native_symbols),
            ],
            check=True,
        )

        if parsed.upload_sentry:
            upload_proc = subprocess.run(
                [
                    sys.executable,
                    str(SRC_ROOT / "scripts/android/upload-sentry-symbols.py"),
                    "--file",
                    str(out / native_symbols),
                ]
            )
            if upload_proc.returncode != 0:
                die(
                    f"drafted v{version}, but Sentry native symbol upload "
                    "failed; retry with: "
                    f"scripts/android/upload-sentry-symbols.py v{version}",
                    code=upload_proc.returncode,
                )

    print(
        f"{PROG}: drafted v{version} (versionCode {code}, crash reporting {crash_reporting}), "
        f"unsigned APK SHA-256 {apk_sha256}.",
        file=sys.stderr,
    )
    print(
        f"{PROG}: send the maintainer that SHA-256 to check, then sign on the "
        f"Mac: scripts/android/sign-release.py v{version}",
        file=sys.stderr,
    )
    if sentry_dsn and not parsed.upload_sentry:
        print(
            f"{PROG}: upload native debug symbols to Sentry: "
            f"scripts/android/upload-sentry-symbols.py v{version}",
            file=sys.stderr,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
