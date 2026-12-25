#!/usr/bin/env python3
"""Subsecond, dependency-free collector capability probe, not application coverage."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

from measure import write_json

ROOT = Path(__file__).resolve().parents[2]
PROGRAM = """fn choose(value: bool) -> u8 {
    if value { 1 } else { 2 }
}
fn main() { assert_eq!(choose(true), 1); }
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()
    started = time.monotonic()
    pin = re.search(
        r'^channel = "([^"]+)"',
        (ROOT / "rust-toolchain.toml").read_text(),
        re.M,
    ).group(1)
    version = subprocess.check_output(["rustc", "-vV"], text=True)
    if re.search(r"^release: (.+)$", version, re.M).group(1) != pin:
        raise ValueError("probe must use the repository's exact compiler pin")
    host = re.search(r"^host: (.+)$", version, re.M).group(1)
    sysroot = subprocess.check_output(
        ["rustc", "--print", "sysroot"], text=True
    ).strip()
    tools = Path(sysroot) / "lib/rustlib" / host / "bin"
    if not (tools / "llvm-cov").is_file():
        raise ValueError(
            f"install matching tools with: rustup component add llvm-tools-preview --toolchain {pin}"
        )
    llvm = subprocess.check_output(
        [str(tools / "llvm-cov"), "--version"], text=True
    ).strip()
    with tempfile.TemporaryDirectory(
        prefix="tntmux-rust-coverage-"
    ) as temporary:
        folder = Path(temporary)
        source, binary = folder / "probe.rs", folder / "probe"
        source.write_text(PROGRAM)
        subprocess.run(
            [
                "rustc",
                "--crate-name",
                "ci_coverage_probe",
                "-C",
                "instrument-coverage",
                str(source),
                "-o",
                str(binary),
            ],
            check=True,
        )
        env = dict(os.environ, LLVM_PROFILE_FILE=str(folder / "probe.profraw"))
        subprocess.run([str(binary)], env=env, check=True)
        subprocess.run(
            [
                str(tools / "llvm-profdata"),
                "merge",
                "-sparse",
                str(folder / "probe.profraw"),
                "-o",
                str(folder / "probe.profdata"),
            ],
            check=True,
        )
        data = json.loads(
            subprocess.check_output(
                [
                    str(tools / "llvm-cov"),
                    "export",
                    str(binary),
                    "-instr-profile=" + str(folder / "probe.profdata"),
                ],
                text=True,
            )
        )
    totals = data["data"][0]["totals"]
    if totals["regions"]["notcovered"] < 1:
        raise ValueError(
            "collector failed to expose the intentionally omitted false outcome"
        )
    report = {
        "schema_version": 1,
        "compiler": pin,
        "llvm": llvm,
        "fixture": PROGRAM,
        "totals": totals,
        "actual_branches_available": totals["branches"]["count"] > 0,
        "elapsed_seconds": time.monotonic() - started,
        "scope": "tiny capability fixture only; regions are not branches; no app target qualification",
    }
    write_json(Path(args.out), report)
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
