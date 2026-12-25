#!/usr/bin/env python3
"""Compile a bounded set of designated paste faults together; replay real JVM assertions."""

import argparse
import fcntl
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import time

from measure import write_json

ROOT = Path(__file__).resolve().parents[2]
SOURCE = "android/core/input/src/main/kotlin/com/tntmux/core/input/BracketedPasteModeTracker.kt"
CONTRACT = "android/core/input/src/test/kotlin/com/tntmux/core/input/PasteModeContract.kt"
SUPPORT_SOURCES = (
    "android/core/input/src/main/kotlin/com/tntmux/core/input/ApplicationScroll.kt",
)
FAULTS = [
    (
        "unsafe-unknown-paste",
        "initialBracketedPaste: Boolean = true,",
        "initialBracketedPaste: Boolean = false,",
    ),
    (
        "wrong-dec-mode",
        "const val BRACKETED_PASTE_MODE = 2004",
        "const val BRACKETED_PASTE_MODE = 2005",
    ),
    (
        "lost-fragment-state",
        "fun accept(bytes: ByteArray) {",
        "fun accept(bytes: ByteArray) {\n        state = State.GROUND",
    ),
    (
        "stale-csi-parameter",
        "        csiContains2004 = false",
        "        // fault: keep the preceding CSI parameter",
    ),
    ("ignored-cancellation", "if (value == CAN || value == SUB)", "if (false)"),
    (
        "ignored-ris-reset",
        "'c'.code ->\n                if (!escapeHasIntermediate)",
        "'c'.code ->\n                if (false)",
    ),
]


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def mutate(source, before, after):
    if source.count(before) != 1:
        raise ValueError(
            "designated fault no longer matches exactly once: " + before
        )
    return source.replace(before, after)


def compilation_key(compiler, stdlib, java):
    # Include the real input types and the generator.
    # Never reuse execution results, only compilation of these exact inputs.
    identity = [
        *(sha256(ROOT / path) for path in (SOURCE, CONTRACT, *SUPPORT_SOURCES)),
        sha256(__file__),
        sha256(stdlib),
        str(Path(compiler).resolve()),
        subprocess.check_output(
            [java, "-version"], stderr=subprocess.STDOUT, text=True
        ),
    ]
    return hashlib.sha256(json.dumps(identity).encode()).hexdigest()


def cached_compile(cache, key, compile_jar):
    """Reuse compiled inputs only. The healthy control and every fault always execute."""
    cache.mkdir(parents=True, exist_ok=True)
    with (cache / (key + ".lock")).open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        jar, receipt = cache / (key + ".jar"), cache / (key + ".json")
        if jar.is_file() and receipt.is_file():
            if json.loads(receipt.read_text()).get("sha256") == sha256(jar):
                return jar, "hit"
        with tempfile.TemporaryDirectory(
            prefix="compile-", dir=cache
        ) as temporary:
            staged = Path(temporary) / "faults.jar"
            compile_jar(staged)
            if not staged.is_file() or not staged.stat().st_size:
                raise ValueError("compiler did not produce fault inputs")
            digest = sha256(staged)
            staged.replace(jar)
            write_json(receipt, {"sha256": digest})
        return jar, "built"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compiler", required=True)
    parser.add_argument("--stdlib", required=True)
    parser.add_argument("--java", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--cache", required=True)
    args = parser.parse_args()
    started = time.monotonic()
    source = (ROOT / SOURCE).read_text()
    with tempfile.TemporaryDirectory(
        prefix="tntmux-paste-faults-"
    ) as temporary:
        folder = Path(temporary)
        sources = [
            str(ROOT / path) for path in (SOURCE, CONTRACT, *SUPPORT_SOURCES)
        ]
        factories = []
        for index, (name, before, after) in enumerate(FAULTS):
            prefix = f"Fault{index}"
            mutant = mutate(source, before, after).replace(
                "BracketedPasteMode", prefix
            )
            path = folder / f"{prefix}.kt"
            path.write_text(mutant)
            sources.append(str(path))
            factories.append(f'''"{name}" to {{
                val tracker = com.tntmux.core.input.{prefix}Tracker()
                PasteModeSubject(tracker::accept) {{ tracker.useBracketedPaste }}
            }}''')
        main = folder / "FaultMain.kt"
        main.write_text(
            """package com.tntmux

import com.tntmux.core.input.PasteModeContract
import com.tntmux.core.input.PasteModeSubject
fun main() {
    PasteModeContract.all {
        val tracker = com.tntmux.core.input.BracketedPasteModeTracker()
        PasteModeSubject(tracker::accept) { tracker.useBracketedPaste }
    }
    println("ORIGINAL-PASS")
    val faults: List<Pair<String, () -> PasteModeSubject>> = listOf(
"""
            + ",\n".join(factories)
            + """)
    for ((name, factory) in faults) {
        try {
            PasteModeContract.all(factory)
            error("Designated fault survived: $name")
        } catch (error: PasteModeContract.Violation) {
            println("KILLED $name")
        }
    }
}
"""
        )
        # The verified compiler pin, runtime/stdlib, production, exact assertions,
        # and generator all invalidate compilation. Never reuse execution results.
        key = compilation_key(args.compiler, args.stdlib, args.java)
        classes, cache_state = cached_compile(
            Path(args.cache),
            key,
            lambda output: subprocess.run(
                [args.compiler, *sources, str(main), "-d", str(output)],
                check=True,
            ),
        )
        # Compile/process failure and unrelated exceptions are failures, not fault kills.
        result = subprocess.check_output(
            [
                args.java,
                "-cp",
                str(classes) + ":" + args.stdlib,
                "com.tntmux.FaultMainKt",
            ],
            text=True,
        )
        expected = ["ORIGINAL-PASS", *("KILLED " + f[0] for f in FAULTS)]
        if result.splitlines() != expected:
            raise ValueError("fault execution inventory differs")
        print(result, end="")
    receipt = {
        "schema_version": 1,
        "original_passed": True,
        "designated": [f[0] for f in FAULTS],
        "killed": [f[0] for f in FAULTS],
        "source_sha256": sha256(ROOT / SOURCE),
        "contract_sha256": sha256(ROOT / CONTRACT),
        "support_sha256": {
            path: sha256(ROOT / path) for path in SUPPORT_SOURCES
        },
        "elapsed_seconds": time.monotonic() - started,
        "compiled_inputs_cache": cache_state,
        "execution_fresh": True,
        "scope": "designated paste faults only; not a general mutation score",
    }
    write_json(Path(args.out), receipt)
    print(json.dumps(receipt, sort_keys=True))


if __name__ == "__main__":
    main()
