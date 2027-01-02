"""Inputs and evidence for the two measured Rust feedback phases."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

import measure

CATALOG = "android/gradle/libs.versions.toml"
JVM_PIN_INPUTS = {
    "scripts/jvm/pins.sh",
    "scripts/jvm/fetch-test-deps.sh",
    "scripts/toolchain/catalog.sh",
}
COVERAGE_INPUTS = {
    "scripts/ci/run-rust-coverage.sh",
    "scripts/ci/rust_coverage.py",
    "scripts/ci/rust_targets.py",
    "scripts/ci/rust_feedback.py",
    "scripts/ci/source_patches.py",
    "scripts/ci/patch_series.py",
    "scripts/ci/coverage_gate.py",
    "scripts/ci/coverage-floors.json",
    "scripts/ci/coverage-exclusions.json",
    "scripts/ci/phase.sh",
    "scripts/jvm/run-jvm-test.py",
    *JVM_PIN_INPUTS,
    "scripts/jvm/gen-bindings.sh",
    "scripts/ci/cargo_artifact.py",
    "scripts/ci/measure.py",
    "android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt",
}
REPORTS = {
    "rust-coverage": ("rust-plain.json",),
    "rust-harness": ("rust-plain.json", "rust.json"),
}


def jvm_versions(root, revision):
    """The two catalog pins fetched by scripts/jvm/pins.sh at this revision."""
    try:
        import tomllib

        catalog = subprocess.check_output(
            ["git", "show", f"{revision}:{CATALOG}"],
            cwd=root,
            stderr=subprocess.DEVNULL,
            text=True,
        )
        versions = tomllib.loads(catalog)["versions"]
        pins = [versions[key] for key in ("kotlin", "jna")]
        return (
            pins if all(isinstance(pin, str) and pin for pin in pins) else None
        )
    except (
        ImportError,
        KeyError,
        TypeError,
        ValueError,
        subprocess.CalledProcessError,
    ):
        # Older developer Pythons lack tomllib. Keep both proofs whenever either tree's pins are unknown.
        return None


def jvm_pins_changed(root, paths, start):
    if CATALOG not in paths:
        return False
    current = jvm_versions(root, "HEAD")
    return current is None or current != jvm_versions(root, start)


def tool_versions(root, phase):
    commands = {
        "rustc": ["rustc", "-vV"],
        "cargo": ["cargo", "--version"],
        "cc": ["cc", "--version"],
        "tmux": ["tmux", "-V"],
        "openssh": ["ssh", "-V"],
    }
    if phase == "rust-harness":
        java = (
            str(Path(os.environ["JAVA_HOME"]) / "bin/java")
            if os.environ.get("JAVA_HOME")
            else "java"
        )
        commands.update(
            java=[java, "-version"],
            docker=[
                "docker",
                "version",
                "--format",
                "{{.Client.Version}} {{.Server.Version}}",
            ],
        )
    return {
        name: subprocess.check_output(
            command, cwd=root, stderr=subprocess.STDOUT, timeout=5, text=True
        ).strip()
        for name, command in commands.items()
    }


def current_image(root):
    return subprocess.check_output(
        ["scripts/harness/build-image.sh", "--print-id"],
        cwd=root,
        text=True,
        stderr=subprocess.DEVNULL,
        timeout=5,
    ).strip()


def inputs(root, phase, command, harness_image=None):
    """Git tree entries cover whole crate and harness directories, including test data and image inputs."""
    paths = {
        ".cargo",
        "Cargo.toml",
        "Cargo.lock",
        "rust-toolchain.toml",
        "crates",
        "patches",
        "third_party/crates",
        "third_party/termlib",
        "android/termlib/patches",
        "scripts/ci/termlib_sources.py",
        ".github/workflows/ci.yml",
        "scripts/toolchain",
        "scripts/ci/feedback.py",
        "scripts/ci/build_cache.py",
        "scripts/ci/allocation.py",
        "scripts/ci/phase_pool.py",
        *COVERAGE_INPUTS,
    }
    pins = []
    if phase == "rust-harness":
        paths.update(("scripts/harness", "scripts/jvm"))
        pins = jvm_versions(root, "HEAD")
        if pins is None:
            return None
    try:
        entries = subprocess.check_output(
            ["git", "ls-tree", "-z", "HEAD", "--", *sorted(paths)], cwd=root
        )
        return {
            "phase": phase,
            "command": command,
            "tree_inputs": hashlib.sha256(entries).hexdigest(),
            "jvm_pins": pins,
            "python": sys.version,
            "tools": tool_versions(root, phase),
            "harness_image": (harness_image or current_image(root))
            if phase == "rust-harness"
            else None,
        }
    except (OSError, subprocess.SubprocessError):
        # Missing evidence only costs a fresh run, including when a pruned harness image needs rebuilding.
        return None


def record(root, directory, phase, command, plan):
    image = None
    if phase == "rust-harness":
        # Another checkout can rebuild the tag while this run exercises its pinned image ID.
        image = json.loads((directory / "coverage/rust.json").read_text()).get(
            "harness_image"
        )
        if not image:
            return
    measured = inputs(root, phase, command, image)
    if measured:
        measure.write_json(
            directory / "rust-proof.json",
            {
                "inputs": measured,
                "run": directory.name,
                "commit": plan["source_commit"],
                "run_id": plan["event"]["run_id"],
                "attempt": plan["event"]["attempt"],
            },
        )


def matching(root, directory, phase, command):
    try:
        proof = json.loads((directory / "rust-proof.json").read_text())
    except (OSError, ValueError):
        return None
    if (
        proof["inputs"]["phase"] == phase
        and all(
            (directory / "coverage" / name).is_file() for name in REPORTS[phase]
        )
        and proof["inputs"] == inputs(root, phase, command)
    ):
        return proof
    return None
