#!/usr/bin/env python3
"""Build a locked Cargo target and return its actual artifact path on stdout."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import uuid

from measure import write_json

ROOT = Path(__file__).resolve().parents[2]


def select(messages, package, name, kind):
    matches = []
    for message in messages:
        if message.get("reason") != "compiler-artifact":
            continue
        target = message["target"]
        if message["package_id"] != package or target["name"] != name:
            continue
        if kind == "bin" and "bin" in target["kind"]:
            path = message.get("executable")
        elif kind == "cdylib" and "cdylib" in target["crate_types"]:
            libraries = [
                p
                for p in message["filenames"]
                if Path(p).suffix in (".so", ".dylib", ".dll")
            ]
            path = libraries[0] if len(libraries) == 1 else None
        else:
            continue
        if path:
            matches.append(Path(path).resolve())
    if len(matches) != 1 or not matches[0].is_file():
        raise ValueError("missing/ambiguous built artifact: " + name)
    return matches[0]


def build(package, name, kind, features=None, profile="dev", target=None):
    metadata = json.loads(
        subprocess.check_output(
            [
                "cargo",
                "metadata",
                "--format-version",
                "1",
                "--no-deps",
                "--locked",
            ],
            cwd=ROOT,
        )
    )
    identities = [p["id"] for p in metadata["packages"] if p["name"] == package]
    if len(identities) != 1:
        raise ValueError("missing/ambiguous workspace package: " + package)
    command = [
        "cargo",
        "build",
        "--locked",
        "--message-format=json-render-diagnostics",
        "-p",
        package,
        "--profile",
        profile,
    ]
    if kind == "bindings":
        command += ["--lib", "--bin", "uniffi-bindgen"]
        features = "bindgen"
    else:
        command += ["--bin", name] if kind == "bin" else ["--lib"]
    if features:
        command += ["--features", features]
    if target:
        command += ["--target", target]
    messages = []
    with subprocess.Popen(
        command, cwd=ROOT, stdout=subprocess.PIPE, text=True
    ) as process:
        for line in process.stdout:
            try:
                message = json.loads(line)
            except ValueError:
                print(line, end="", file=sys.stderr)
                continue
            messages.append(message)
            if message.get("reason") == "compiler-message":
                print(
                    message["message"].get("rendered", ""),
                    end="",
                    file=sys.stderr,
                )
        code = process.wait()
    artifacts = [m for m in messages if m.get("reason") == "compiler-artifact"]
    finished = any(
        m.get("reason") == "build-finished" and m.get("success")
        for m in messages
    )
    resolved = None
    resolution_error = None
    if code == 0 and finished:
        try:
            resolved = (
                {
                    "library": str(
                        select(messages, identities[0], name, "cdylib")
                    ),
                    "binary": str(
                        select(messages, identities[0], "uniffi-bindgen", "bin")
                    ),
                }
                if kind == "bindings"
                else select(messages, identities[0], name, kind)
            )
        except ValueError as error:
            resolution_error = error
    receipt = {
        "schema_version": 1,
        "package": package,
        "target_name": name,
        "kind": kind,
        "profile": profile,
        "target": target,
        "features": features,
        "cargo_target_dir": os.environ.get("CARGO_TARGET_DIR"),
        "complete": code == 0 and finished and resolved is not None,
        "artifact_paths": resolved
        if isinstance(resolved, dict)
        else (str(resolved) if resolved else None),
        "fresh_artifacts": sum(m["fresh"] for m in artifacts),
        "rebuilt_artifacts": sum(not m["fresh"] for m in artifacts),
        "invalidation_reason": "Cargo fingerprint decision; individual miss causes not attributed",
    }
    directory = os.environ.get("TNTMUX_CI_RUN_DIR")
    if directory:
        write_json(
            Path(directory) / ("cargo-" + uuid.uuid4().hex + ".json"), receipt
        )
    print(
        f"Cargo {name}: {receipt['fresh_artifacts']} fresh, {receipt['rebuilt_artifacts']} rebuilt; "
        f"complete={receipt['complete']}",
        file=sys.stderr,
    )
    if code:
        raise subprocess.CalledProcessError(code, command)
    if not finished:
        raise ValueError("Cargo did not report successful completion")
    if resolution_error:
        raise resolution_error
    return resolved


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("package")
    parser.add_argument("name")
    parser.add_argument("kind", choices=("bin", "cdylib", "bindings"))
    parser.add_argument("--features")
    parser.add_argument(
        "--profile", default=os.environ.get("TNTMUX_HOST_PROFILE", "dev")
    )
    parser.add_argument("--target")
    args = parser.parse_args()
    result = build(**vars(args))
    print(json.dumps(result) if isinstance(result, dict) else result)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(str(error), file=sys.stderr)
        raise SystemExit(1)
