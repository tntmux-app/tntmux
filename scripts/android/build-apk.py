#!/usr/bin/env python3
"""Build the TNTmux Android APK end to end.

1. android/gradlew fetches and verifies the pinned Gradle distribution.
2. Gradle :app:assembleDebug (or assembleRelease) runs under committed
   dependency locking and SHA-256 verification metadata with no --write-*
   flags, so any drift from the committed pins fails the build. It
   cross-builds libtntmux_ffi.so with cargo-ndk (arm64-v8a, x86_64, --locked)
   and generates the uniffi Kotlin bindings (android/build-logic).

--release builds the optimized APK on demand: shrunk and optimized by R8, and
not debuggable, but profileable from the shell (AndroidManifest.xml). It is
signed with this machine's debug key so it installs over (and back under) a
debug build signed by the same machine.

--distribution builds the unsigned release APK (docs/releasing.md) at
version.properties' version and a code from main's history
(scripts/android/version.sh). It requires a clean tree on origin/main's
first-parent history and prints the APK's version and SHA-256 before its path.

Usage:
  scripts/android/build-apk.py [--acceptance <apk-dir> | --release | --distribution]
"""

import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]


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


def ci_phase(name, cmd, cwd, env):
    """Runs cmd directly, or through scripts/ci/measure.py when TNTMUX_CI_RUN_DIR is set."""
    if env.get("TNTMUX_CI_RUN_DIR"):
        full_cmd = [
            sys.executable,
            str(SRC_ROOT / "scripts/ci/measure.py"),
            "run",
            name,
            "--",
            *cmd,
        ]
    else:
        full_cmd = list(cmd)
    result = subprocess.run(full_cmd, cwd=cwd, env=env, stdout=sys.stderr)
    if result.returncode != 0:
        raise SystemExit(
            128 + (-result.returncode)
            if result.returncode < 0
            else result.returncode
        )


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    variant = "debug"
    distribution = False
    acceptance_dir = None

    if not args:
        pass
    elif args[0] == "--acceptance":
        if len(args) != 2 or not args[1]:
            die("--acceptance needs an output directory", code=2)
        acceptance_dir = Path(args[1])
    elif args == ["--release"]:
        variant = "release"
    elif args == ["--distribution"]:
        variant = "release"
        distribution = True
    elif args in (["-h"], ["--help"]):
        print(__doc__.strip())
        return 0
    else:
        print(
            f"usage: {PROG} [--acceptance <apk-dir> | --release | --distribution]",
            file=sys.stderr,
        )
        return 2

    env = dict(os.environ, TNTMUX_CI_ROOT=str(SRC_ROOT))
    task = ":app:assembleDebug"
    signing = []
    dist_version_name = ""
    dist_version_code = ""

    if distribution:
        status = subprocess.check_output(
            ["git", "-C", str(SRC_ROOT), "status", "--porcelain"],
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if status.strip():
            die("a distribution build needs a clean tree")
        # Only main's own commits: its first-parent history only grows, so each
        # release upgrades the last, and no branch build can take a version main
        # has not reached.
        subprocess.run(
            ["git", "-C", str(SRC_ROOT), "fetch", "-q", "origin", "main"],
            check=True,
        )
        head = subprocess.check_output(
            ["git", "-C", str(SRC_ROOT), "rev-parse", "HEAD"], text=True
        ).strip()
        first_parents = subprocess.check_output(
            [
                "git",
                "-C",
                str(SRC_ROOT),
                "rev-list",
                "--first-parent",
                "origin/main",
            ],
            text=True,
        ).splitlines()
        if head not in first_parents:
            die(
                "a distribution build is of a commit on origin/main's first-parent history"
            )
        task = ":app:assembleRelease"
        dist_version_name, dist_version_code = read_distribution_version()
        # Pass the same validated release name that the draft uses.
        signing = [
            f"-PtntmuxDistributionVersion={dist_version_code}:{dist_version_name}"
        ]
    elif variant == "release":
        # AGP's command-line signing properties keep key material uncommitted.
        android_user_home = Path(
            os.environ.get("ANDROID_USER_HOME") or str(Path.home() / ".android")
        )
        keystore = android_user_home / "debug.keystore"
        if not keystore.is_file():
            die(
                f"no debug keystore at {keystore}; build a debug APK on this machine first"
            )
        task = ":app:assembleRelease"
        signing = [
            f"-Pandroid.injected.signing.store.file={keystore}",
            "-Pandroid.injected.signing.store.password=android",
            "-Pandroid.injected.signing.key.alias=androiddebugkey",
            "-Pandroid.injected.signing.key.password=android",
        ]

    # Acceptance installs these APKs on two emulators: the debug app and its
    # device tests, the Keystore suites, and the minified app with its smoke.
    test_tasks = []
    receipt = []
    if acceptance_dir is not None:
        test_tasks = [
            ":app:lintDebug",
            ":app:assembleDebugAndroidTest",
            ":core:keyvault:assembleDebugAndroidTest",
            ":core:secrets:assembleDebugAndroidTest",
            ":app:assembleMinified",
            ":app:smoke:assembleMinified",
        ]
        receipt = [
            sys.executable,
            str(SRC_ROOT / "scripts/ci/gradle_run.py"),
            "--",
        ]

    gradle = str(SRC_ROOT / "android/gradlew")
    print(f"{PROG}: gradle {task} (locked + verified)", file=sys.stderr)
    gradle_cmd = [
        *receipt,
        gradle,
        "--configuration-cache",
        "--console=plain",
    ]
    if distribution:
        gradle_cmd.append("--no-build-cache")
    project_cache = env.get("TNTMUX_GRADLE_PROJECT_CACHE_DIR", "")
    if project_cache:
        gradle_cmd.append(f"--project-cache-dir={project_cache}")
    gradle_cmd.extend(signing)
    gradle_cmd.extend([":app:checkCoverageIsolation", task, *test_tasks])
    ci_phase(
        "android.apk-gradle", gradle_cmd, cwd=SRC_ROOT / "android", env=env
    )

    suffix = "-unsigned" if distribution else ""
    apk = (
        SRC_ROOT
        / f"android/app/build/outputs/apk/{variant}/app-{variant}{suffix}.apk"
    )
    if not apk.is_file():
        die(f"build succeeded but {apk} is missing")

    subprocess.run(
        [
            sys.executable,
            str(SRC_ROOT / "scripts/ci/policy.py"),
            "--apk",
            str(apk),
        ],
        check=True,
        stdout=sys.stderr,
    )

    if acceptance_dir is not None:
        minified_apk = (
            SRC_ROOT / "android/app/build/outputs/apk/minified/app-minified.apk"
        )
        subprocess.run(
            [
                sys.executable,
                str(SRC_ROOT / "scripts/ci/policy.py"),
                "--apk",
                str(minified_apk),
            ],
            check=True,
            stdout=sys.stderr,
        )
        acceptance_dir.mkdir(parents=True, exist_ok=True)
        for src in (
            apk,
            SRC_ROOT
            / "android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
            SRC_ROOT
            / "android/core/keyvault/build/outputs/apk/androidTest/debug/keyvault-debug-androidTest.apk",
            SRC_ROOT
            / "android/core/secrets/build/outputs/apk/androidTest/debug/secrets-debug-androidTest.apk",
            minified_apk,
            SRC_ROOT
            / "android/app/smoke/build/outputs/apk/minified/smoke-minified.apk",
        ):
            shutil.copy2(src, acceptance_dir / src.name)
    elif distribution:
        print(
            f"{PROG}: {dist_version_name} (versionCode {dist_version_code}), "
            "unsigned; SHA-256:",
            file=sys.stderr,
        )
        print(sha256_file(apk), file=sys.stderr)
    elif variant == "release":
        print(
            f"{PROG}: install over the current build with: adb install -r {apk}",
            file=sys.stderr,
        )

    print(apk)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
