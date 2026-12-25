#!/usr/bin/env python3
"""Headless JVM FFI proof (CI + local).

Pipeline: fetch pinned toolchain -> generate Kotlin bindings from the built
cdylib -> compile bindings + TntmuxCoreTest.kt with the pinned kotlinc ->
start a harness container -> run the test over JNA against the freshly built
libtntmux_ffi.so.

The runtime half needs the harness (TNTMUX_DOCKER_HARNESS=1). Without it the
script compiles, prints SKIP, and exits 0 so a machine without Docker still
checks the compile; CI's step requires the variable (measure.py --require-env).
It needs a JDK: JAVA_HOME's, or java on PATH (scripts/toolchain/install.py jdk
installs JDK 21; see docs/toolchain-pins.md).

Usage:
  scripts/jvm/run-jvm-test.py
"""

import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]
RUN_ID_RE = re.compile(r"\A[A-Za-z0-9_.-]+\Z")


def die(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def env_with_java():
    env = dict(os.environ)
    env["TNTMUX_CI_ROOT"] = str(SRC_ROOT)
    java_home = env.get("JAVA_HOME", "")
    if java_home:
        env["PATH"] = f"{java_home}/bin:{env.get('PATH', '')}"
    return env


def ci_phase(name, cmd, env, capture=False):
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
    if capture:
        return subprocess.run(
            full_cmd,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    return subprocess.run(full_cmd, env=env, check=True)


def read_jvm_pins(env):
    """Reads the pinned JNA filename and compiler directory from scripts/jvm/pins.sh."""
    out = subprocess.check_output(
        [
            "bash",
            "-c",
            '. "$1" && printf "%s\\n%s\\n" "$(tntmux_jvm_file jna)" "$(tntmux_jvm_compiler_directory)"',
            "pins",
            str(SRC_ROOT / "scripts/jvm/pins.sh"),
        ],
        env=env,
        text=True,
    ).splitlines()
    if len(out) != 2:
        die("could not read pinned JNA/kotlinc paths from scripts/jvm/pins.sh")
    return out[0], out[1]


def harness_run_label(prefix, env):
    run_id = (
        env.get("TNTMUX_HARNESS_RUN_ID")
        or f"{prefix}-{os.getpid()}-{time.time_ns()}"
    )
    if not RUN_ID_RE.match(run_id):
        die(f"TNTMUX_HARNESS_RUN_ID={run_id} must match [A-Za-z0-9_.-]+")
    return f"tntmux-harness={run_id}"


def main():
    env = env_with_java()
    cache = Path(env.get("TNTMUX_JVM_CACHE") or str(SRC_ROOT / ".ci/jvm-cache"))
    if not shutil.which("java", path=env.get("PATH")):
        die("needs a JDK: set JAVA_HOME, or put java on PATH")

    ci_phase(
        "jvm.toolchain",
        [str(SRC_ROOT / "scripts/jvm/fetch-test-deps.sh")],
        env,
    )
    ci_phase(
        "jvm.bindings",
        [str(SRC_ROOT / "scripts/jvm/gen-bindings.sh")],
        env,
    )

    library_meta = json.loads(
        (SRC_ROOT / "target/uniffi-kotlin/.tntmux-library.json").read_text(
            encoding="utf-8"
        )
    )
    lib_path = Path(library_meta["library"])

    jna_file, compiler_rel = read_jvm_pins(env)
    jna_jar = cache / jna_file
    compiler_dir = cache / compiler_rel / "kotlinc"
    kotlinc = compiler_dir / "bin/kotlinc"
    stdlib = compiler_dir / "lib/kotlin-stdlib.jar"

    classes = SRC_ROOT / "target/jvm-test/classes"
    shutil.rmtree(classes, ignore_errors=True)
    classes.mkdir(parents=True, exist_ok=True)

    print(f"{PROG}: compiling Kotlin (bindings + test)")
    ci_phase(
        "jvm.kotlin-compile",
        [
            str(kotlinc),
            "-cp",
            str(jna_jar),
            "-d",
            str(classes),
            str(SRC_ROOT / "target/uniffi-kotlin/com/tntmux/ffi/tntmux_ffi.kt"),
            str(
                SRC_ROOT
                / "android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt"
            ),
            str(SRC_ROOT / "crates/tntmux-ffi/tests/jvm/TntmuxCoreTest.kt"),
        ],
        env,
    )

    if env.get("TNTMUX_DOCKER_HARNESS") != "1":
        print(
            f"{PROG}: SKIP runtime half (TNTMUX_DOCKER_HARNESS != 1); "
            "compile half passed"
        )
        return 0

    # The Docker daemon is shared: use this run's image ID (CI pins
    # TNTMUX_HARNESS_IMAGE once per run; else this checkout's content tag) and
    # label the container with this run's id so scripts/harness/sweep.sh can
    # reap it after a stop without touching other runs.
    image = (
        env.get("TNTMUX_HARNESS_IMAGE")
        or subprocess.check_output(
            [str(SRC_ROOT / "scripts/harness/build-image.sh"), "--print-id"],
            env=env,
            text=True,
        ).strip()
    )
    label = harness_run_label("jvm", env)

    work = Path(tempfile.mkdtemp())
    cid = ""
    try:
        key_path = work / "id_ed25519"
        subprocess.run(
            [
                "ssh-keygen",
                "-q",
                "-t",
                "ed25519",
                "-N",
                "",
                "-f",
                str(key_path),
            ],
            check=True,
            env=env,
        )
        pub_key = (work / "id_ed25519.pub").read_text(encoding="utf-8").strip()
        cid = subprocess.check_output(
            [
                "docker",
                "run",
                "-d",
                "--label",
                label,
                "-e",
                "TMUX_VERSION=3.6",
                "-e",
                "PW_USER_PASSWORD= café exact ",
                "-e",
                f"AUTHORIZED_KEYS={pub_key}",
                "-p",
                "127.0.0.1:0:22",
                image,
            ],
            env=env,
            text=True,
        ).strip()

        port_line = subprocess.check_output(
            ["docker", "port", cid, "22/tcp"], env=env, text=True
        ).splitlines()[0]
        port = port_line.rsplit(":", 1)[-1]

        known_hosts = work / "known_hosts"
        ssh_opts = [
            "-o",
            "User=tntmux",
            "-o",
            f"Port={port}",
            "-o",
            f"IdentityFile={key_path}",
            "-o",
            "IdentitiesOnly=yes",
            "-o",
            "StrictHostKeyChecking=accept-new",
            "-o",
            f"UserKnownHostsFile={known_hosts}",
            "-o",
            "BatchMode=yes",
        ]

        ready = False
        for _ in range(120):
            probe = subprocess.run(
                ["ssh", *ssh_opts, "--", "127.0.0.1", "true"],
                env=env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
            if probe.returncode == 0:
                ready = True
                break
            state = subprocess.run(
                ["docker", "inspect", "-f", "{{.State.Running}}", cid],
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
            ).stdout.strip()
            if state != "true":
                print(
                    f"{PROG}: harness container died during startup:",
                    file=sys.stderr,
                )
                subprocess.run(
                    ["docker", "logs", "--tail", "10", cid],
                    env=env,
                    stdout=sys.stderr,
                    stderr=sys.stderr,
                )
                return 1
            time.sleep(0.5)

        if not ready:
            die("sshd not ready within 60s")

        # The Kotlin side creates the tmux session through TntmuxCore.exec. Pass
        # structured host/auth inputs to the russh transport and reuse the host
        # pin recorded by the readiness probe.
        run_env = dict(
            env,
            TNTMUX_JVM_KNOWN_HOSTS=str(known_hosts),
            TNTMUX_JVM_IDENTITY_FILE=str(key_path),
            TNTMUX_JVM_PORT=port,
            TNTMUX_JVM_SESSION="jvm",
            TNTMUX_JVM_SOCKET="jvm",
        )
        print(
            f"{PROG}: running TntmuxCoreTest against container {cid} (port {port})"
        )
        result = ci_phase(
            "jvm.ffi-tests",
            [
                "java",
                "-cp",
                f"{classes}:{jna_jar}:{stdlib}",
                f"-Djna.library.path={lib_path.parent}",
                "TntmuxCoreTestKt",
            ],
            run_env,
            capture=True,
        )
        if result.returncode != 0:
            print(result.stdout.rstrip("\n"), file=sys.stderr)
            print(f"{PROG}: JVM test FAILED", file=sys.stderr)
            return 1
        print(result.stdout.rstrip("\n"))
        if "JVM-FFI-TEST-OK" not in result.stdout:
            die("JVM test did not print JVM-FFI-TEST-OK")
        print(f"{PROG}: PASS")
        return 0
    finally:
        if cid:
            subprocess.run(
                ["docker", "rm", "-f", cid],
                env=env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
