#!/usr/bin/env python3
"""Coarse local feedback selection; full acceptance is explicitly deferred."""

import argparse
import json
import os
import shutil
from pathlib import Path, PurePosixPath
import subprocess
import sys

import measure
import build_cache
import fixtures
import allocation
import android_sources
import phase_pool
import base_ref
import rust_targets
import rust_feedback

ROOT = Path(__file__).resolve().parents[2]
HOST_INPUTS = {
    "third_party/termlib",
    "scripts/ci/termlib_sources.py",
    "scripts/android/pins.sh",
    "version.properties",
    "scripts/android/run-coverage.sh",
    "scripts/ci/coverage_gate.py",
    "scripts/ci/coverage-floors.json",
    "scripts/ci/coverage-exclusions.json",
    "scripts/ci/android_sources.py",
    "scripts/ci/build_cache.py",
    "scripts/ci/gradle_run.py",
    "scripts/ci/allocation.py",
    "scripts/ci/host_run.py",
    "scripts/ci/base_ref.py",
}
# These inputs select the standalone lint lane, including when the host lane runs.
LINT_INPUTS = {
    "scripts/android/run-lint.sh",
    "scripts/ci/host_test_tasks.py",
    "scripts/ci/module_packages.py",
    "scripts/ci/package_cycles.py",
}
BINDING_FIXTURE_INPUTS = {
    "scripts/dev/check-binding-fixture.py",
    "android/gradlew",
    "scripts/android/GradleWrapper.java",
    "android/gradle/libs.versions.toml",
    "android/gradle/verification-metadata.xml",
    "android/build-logic/build.gradle.kts",
    "android/build-logic/settings.gradle.kts",
    "android/build-logic/gradle.lockfile",
    "android/build-logic/settings-gradle.lockfile",
}
BINDING_FIXTURE_DIRS = (
    "android/gradle/wrapper/",
    "android/build-logic/gradle/",
    "android/build-logic/src/main/",
    "android/build-logic/src/test/fixtures/binding-consumers/",
)
# The nightly's phases (phases.json) that rust-coverage runs too, instrumented: the plain tests, the workspace's (whose
# build turns the russh transport on, as russh-unit does) and the local tmux's.
RUN_BY_RUST_COVERAGE = ["test", "local-tmux", "russh-unit"]
# rust-harness runs those and every other Rust test: the Docker harness's and the JVM FFI proof's.
RUN_BY_RUST_HARNESS = [
    *RUN_BY_RUST_COVERAGE,
    "harness-build",
    "harness-smoke",
    "transport-openssh",
    "transport-russh",
    "russh-soak",
    "ffi",
    "jvm",
]
# A pull request runs rust-harness rather than rust-coverage when it changes: the sources whose lines mostly only the
# harness or the JVM proof reach (measured, docs/ci.md), the harness's own tests, crate and support, the dependencies
# and the toolchain, or what the crates' coverage measures with. A push to main that changes the crates always does.
# The testkit exercises the client policy in the plain lane. Real adapter and wire proofs still run in the harness.
FORMAT_INPUTS = {
    ".editorconfig",
    "build.gradle.kts",
    "settings.gradle.kts",
    "gradle.properties",
    "gradle.lockfile",
    "buildscript-gradle.lockfile",
    "settings-gradle.lockfile",
    "gradle/verification-metadata.xml",
    "android/gradle/libs.versions.toml",
    "android/gradlew",
    "android/gradlew.bat",
    "scripts/android/GradleWrapper.java",
    "scripts/ci/kotlin_format.py",
    "scripts/ci/package_cycles.py",
    "scripts/ci/policy.py",
}
SOURCE_PATCH_INPUTS = (
    "patches/",
    "third_party/crates/",
    "scripts/ci/source_patches.py",
    "scripts/ci/patch_series.py",
)
HARNESS_SOURCES = (
    "crates/tntmux-core/src/transport/",
    "crates/tntmux-ffi/",
    *SOURCE_PATCH_INPUTS,
    "crates/tntmux-harness/",
    "scripts/harness/",
    ".cargo/",
)
HARNESS_FILES = {
    "Cargo.toml",
    "Cargo.lock",
    "rust-toolchain.toml",
    "crates/tntmux-core/Cargo.toml",
    "crates/tntmux-testkit/src/enter_gap.rs",
    "crates/tntmux-testkit/src/ops.rs",
    "crates/tntmux-testkit/src/transport_suite.rs",
    *(
        rust_targets.target_source(ROOT, package, name).as_posix()
        for package, names in rust_targets.HARNESS.items()
        for name in names
    ),
}
PASTE_INPUTS = {
    "android/core/input/src/main/kotlin/com/tntmux/core/input/BracketedPasteModeTracker.kt",
    "android/core/input/src/main/kotlin/com/tntmux/core/input/ApplicationScroll.kt",
    "android/core/input/src/test/kotlin/com/tntmux/core/input/PasteModeContract.kt",
    "android/core/input/src/test/kotlin/com/tntmux/core/input/PasteModeContractTest.kt",
    "scripts/ci/paste_faults.py",
    "scripts/jvm/run-paste-faults.sh",
    *rust_feedback.JVM_PIN_INPUTS,
}
CHEAP = [
    "ci-fixtures",
    "policy",
    "prose",
    "code",
    "links",
    "python-format",
    "shell-format",
    "markdown-format",
    "policy-fixtures",
    "shellcheck",
    "emulator-lock-fixtures",
    "emulator-lifecycle-fixtures",
    "kotlinc-cache-fixtures",
    "fmt",
]
# A pull request that changes only Markdown documentation changes none of the other cheap checks'
# inputs (no fixture reads the repo's Markdown but the export scrub, which the policy check runs too, and the
# prose, link, and Markdown formatting checks read it); they run on the push to main.
DOCUMENTATION_ONLY = ["policy", "prose", "links", "markdown-format"]
FORBIDDEN = {
    "android.emulator-boot",
    "android.background-hold",
    "harness-build",
    "harness-smoke",
    "apk",
    "android",
    "android-keystore",
    "jvm",
    "ffi",
}
# The Gradle tasks that cross-build the Rust library for Android (`android/build-logic`'s `RustLibraryPlugin`): the host
# tests and lint need only its Kotlin bindings.
CROSS_BUILD = "rustJniLibs"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT).decode().strip()


def diff_start(base, pull_request=True):
    """Where a change is diffed from: a pull request's merge base, a push's previous commit, or a fresh history's
    empty tree (base_ref.py), where every path is new."""
    if base == base_ref.EMPTY_TREE:
        return base
    git("cat-file", "-e", base + "^{commit}")
    return git("merge-base", base, "HEAD") if pull_request else base


def changed_paths(base, pull_request=True):
    start = diff_start(base, pull_request)
    return paths_since(start)


def paths_since(start):
    parts = (
        subprocess.check_output(
            [
                "git",
                "diff",
                "--name-status",
                "-z",
                "--find-renames",
                start,
                "HEAD",
            ],
            cwd=ROOT,
        )
        .decode()
        .split("\0")
    )
    paths = []
    while parts and parts[0]:
        status = parts.pop(0)
        count = 2 if status.startswith(("R", "C")) else 1
        if len(parts) < count:
            raise ValueError("incomplete changed-path record")
        paths.extend(parts[:count])
        del parts[:count]
    return sorted(set(paths))


LIVE_DEFERRAL = "Deferred to the live-host nightly"


# What runs clippy's check besides the Rust sources: its configuration, its report, and the script that runs it.
CLIPPY_INPUTS = {
    "clippy.toml",
    "scripts/ci/clippy_report.py",
    "scripts/ci/lint.py",
}
# What changes R8's list of the app's unused code, outside `android/`.
R8_UNUSED_INPUTS = {
    "scripts/android/run-r8-unused.sh",
    "scripts/ci/r8_unused.py",
}
RUST_TEST_CRATES = ("crates/tntmux-harness/", "crates/tntmux-testkit/")


def rust_test_only(path):
    """Return whether a path is a Rust test crate or integration test."""
    parts = PurePosixPath(path).parts
    if ".." in parts:
        return False
    if path.startswith(RUST_TEST_CRATES):
        return True
    return (
        len(parts) >= 4
        and parts[0] == "crates"
        and parts[1] not in {"", "."}
        and parts[2] == "tests"
    )


def documentation_path(path):
    return path.endswith(".md") and (
        path.startswith("docs/")
        or "/" not in path
        or path.endswith("/README.md")
    )


def r8_input(path):
    """Whether a path can change R8's list of the app's unused code: what builds the app, its tests and docs aside."""
    if (
        path in R8_UNUSED_INPUTS
        or path in HOST_INPUTS
        or path.startswith("third_party/termlib/")
    ):
        return True
    source = android_sources.module_source(path)
    return (
        path.startswith("android/")
        and not path.startswith("android/core/testing/")
        and not documentation_path(path)
        and not (
            source
            and source[1][:1]
            in {("test",), ("androidTest",), ("testFixtures",)}
        )
    )


def category(path):
    if documentation_path(path):
        return "documentation"
    if path in FORMAT_INPUTS and not path.startswith("android/"):
        return "tooling"
    if path in HOST_INPUTS or path.startswith("third_party/termlib/"):
        return "kotlin"
    if path.startswith(
        ("crates/", "patches/", "third_party/crates/", ".cargo/")
    ) or path in (
        "Cargo.toml",
        "Cargo.lock",
        "rust-toolchain.toml",
        "scripts/ci/source_patches.py",
        "scripts/ci/patch_series.py",
    ):
        return "rust"
    source = android_sources.module_source(path)
    if (source and source[1][:1] == ("androidTest",)) or path in LINT_INPUTS:
        return "platform"
    # The pinned installs a machine with no toolchains builds with (CI's hosted runners).
    if path.startswith("scripts/toolchain/"):
        return "toolchain"
    if path.startswith(("macos/", "scripts/macos/")):
        return "macos"
    if path.startswith("android/"):
        return "kotlin"
    if path == "deny.toml":
        return "dependencies"
    if path.startswith(
        (
            "scripts/",
            ".github/",
            ".agents/",
            ".githooks/",
            ".vale/",
            "lint/",
            "third_party/",
            "docs/",
        )
    ) or path in (
        ".editorconfig",
        ".gitattributes",
        ".vale.ini",
        "sgconfig.yml",
        "clippy.toml",
        "rustfmt.toml",
        "ruff.toml",
        "dprint.json",
        "lychee.toml",
        ".git-blame-ignore-revs",
        ".gitignore",
        ".gitmodules",
        "LICENSE",
        "THIRD_PARTY_NOTICES",
        "lab.env",
        "lab.env.example",
        "version.properties",
    ):
        return "tooling"
    return "unmapped"


def harness_change(paths):
    sources = [path for path in paths if not documentation_path(path)]
    if any(
        path.startswith(HARNESS_SOURCES)
        or path in HARNESS_FILES
        or path in rust_feedback.COVERAGE_INPUTS
        for path in sources
    ):
        return True
    if not sources:
        return False
    return any(
        module is None
        or path == module
        or (module.endswith("/") and path.startswith(module))
        for module in rust_targets.harness_test_modules(ROOT)
        for path in sources
    )


def plan_for(
    paths,
    base,
    pull_request=True,
    start=None,
    using_pins=None,
    previous_tree=None,
):
    pins_changed = rust_feedback.jvm_pins_changed(ROOT, paths, start or base)
    if previous_tree:
        delta = paths_since(previous_tree)
        pins_changed |= rust_feedback.jvm_pins_changed(
            ROOT, delta, previous_tree
        )
        paths = sorted(set(paths).union(delta))
    categories = sorted({category(p) for p in paths})
    unknown = "unmapped" in categories
    documentation_only = pull_request and categories == ["documentation"]
    selected = list(DOCUMENTATION_ONLY if documentation_only else CHEAP)
    if unknown or any(
        path in FORMAT_INPUTS
        or path.startswith("android/gradle/wrapper/")
        or path.endswith((".kt", ".kts"))
        for path in paths
    ):
        selected.append("kotlin-format")
    if unknown or any(path.startswith(SOURCE_PATCH_INPUTS) for path in paths):
        selected.append("source-patch-provenance")
    if unknown or any(
        path.startswith(".github/workflows/")
        or "/.github/workflows/" in path
        or path
        in {"scripts/ci/check-workflows.sh", "scripts/toolchain/pins.py"}
        for path in paths
    ):
        selected.append("workflow-security")
    # A toolchain pin builds everything again where the build runs on the pins (install.py sets
    # TNTMUX_TOOLCHAIN_ROOT); on a runner with its own tools, a pin change is tooling.
    if using_pins is None:
        using_pins = bool(os.environ.get("TNTMUX_TOOLCHAIN_ROOT"))
    rebuild = unknown or ("toolchain" in categories and using_pins)
    termlib_native_input = any(
        path in {"third_party/termlib", "scripts/ci/termlib_sources.py"}
        or path.startswith(("third_party/termlib/", "android/termlib/patches/"))
        for path in paths
    )
    harness_input = pins_changed or harness_change(paths)
    crates = (
        "rust" in categories or rebuild or harness_input or termlib_native_input
    )
    rust_production = any(
        category(path) == "rust" and not rust_test_only(path) for path in paths
    )
    vt_input = termlib_native_input or any(
        path.startswith("crates/tntmux-vt/") and not documentation_path(path)
        for path in paths
    )
    android_rust_production = any(
        category(path) == "rust"
        and not rust_test_only(path)
        and not path.startswith("crates/tntmux-vt/")
        for path in paths
    )
    rust_lint = "rust" in categories and (
        not pull_request or rebuild or android_rust_production
    )
    if "rust" in categories or rebuild or termlib_native_input:
        # The core without the russh transport, which the workspace's own build (rust-coverage's) always turns on.
        selected += ["logic-clippy", "logic-default", "deny"]
    elif "dependencies" in categories:
        selected += ["deny"]
    if CLIPPY_INPUTS.intersection(paths) and "logic-clippy" not in selected:
        selected += ["logic-clippy"]
    # The app and its device tests compiled and linted against this change's bindings, as the nightly does.
    host_lane = (
        "kotlin" in categories
        or "scripts/ci/patch_series.py" in paths
        or rebuild
    )
    if host_lane:
        # Host tests, device tests, Android Lint, dependency analysis, and binding checks share one Gradle run.
        selected += ["host-coverage"]
        # The gate reads the reports (coverage_gate.py): after the host lane's pool, unless it also waits for the
        # crates'.
        selected += [] if crates else ["coverage"]
    # Run the standalone lint lane after the host lane when its script or inventory changes.
    if (
        (rust_lint or "platform" in categories)
        and "host-coverage" not in selected
        or LINT_INPUTS.intersection(paths)
        or unknown
    ):
        selected += ["android-lint"]
    android_lint_compile_only = (
        pull_request
        and "android-lint" in selected
        and not rebuild
        and not unknown
        and not host_lane
        and not {"kotlin", "platform", "toolchain", "unmapped"}.intersection(
            categories
        )
        and not LINT_INPUTS.intersection(paths)
    )
    if (
        rebuild
        or BINDING_FIXTURE_INPUTS.intersection(paths)
        or any(
            not documentation_path(path)
            and path.startswith(BINDING_FIXTURE_DIRS)
            for path in paths
        )
    ):
        selected += ["binding-fixtures"]
    if pins_changed or PASTE_INPUTS.intersection(paths) or unknown:
        selected += ["paste-contract-faults"]
    # R8's list of the code nothing in the app uses, after the host lane: a second Gradle run, of the release build.
    if unknown or rebuild or any(map(r8_input, paths)):
        selected += ["r8-unused"]
    if "macos" in categories or rust_production or vt_input or rebuild:
        selected += ["macos-test"]
    # Every Rust test with the Docker harness, or the plain ones: alone, after the Gradle phases, for memory.
    harness = crates and (not pull_request or rebuild or harness_input)
    if crates:
        selected += ["rust-harness" if harness else "rust-coverage", "coverage"]
    selected += ["feedback-budget"]
    changed_fixtures = pull_request and not unknown
    full = json.loads((ROOT / "scripts/ci/phases.json").read_text())["phases"]
    # Tests against a live host may run nightly in a workflow of their own. The optional file below lists
    # them; without it, nothing is deferred to them.
    lab = ROOT / "scripts/ci/lab-live-phases.json"
    live = json.loads(lab.read_text())["phases"] if lab.is_file() else []
    run_by = RUN_BY_RUST_HARNESS if harness else RUN_BY_RUST_COVERAGE
    return {
        "schema_version": 1,
        "pull_request": bool(pull_request),
        "base": base,
        "diff_start": start or base,
        "source_commit": git("rev-parse", "HEAD"),
        "source_tree": git("rev-parse", "HEAD^{tree}"),
        "changed_paths": paths,
        "categories": categories,
        "selected": selected,
        "android_lint_compile_only": android_lint_compile_only,
        # A PR's fixtures leave out modules its change can't affect; a push to main runs every one.
        "fixture_selection": "changed" if changed_fixtures else "all",
        "deferred_fixtures": sorted(
            set(fixtures.modules())
            - set(
                []
                if documentation_only
                else fixtures.modules(paths if changed_fixtures else None)
            )
        ),
        # Cheap checks a documentation-only pull request leaves to the push to main; not also
        # listed as deferred to full acceptance.
        "left_to_main": [p for p in CHEAP if p not in selected],
        # The nightly's phases this run's crates coverage runs, instrumented; listed as run, not deferred.
        "run_by_rust_coverage": [p for p in full if crates and p in run_by],
        "deferred": [
            {
                "id": p,
                "reason": "Deferred to full acceptance; not executed by feedback",
            }
            for p in full
            if p not in selected
            and p not in CHEAP
            and not (crates and p in run_by)
        ]
        + [
            {"id": p, "reason": LIVE_DEFERRAL + "; not executed by feedback"}
            for p in live
        ],
        "acceptance_workflow": ".github/workflows/acceptance.yml",
        # None of the nightly's expensive fixture phases (FORBIDDEN). The Docker harness only inside rust-harness;
        # never an emulator or a native cross-build.
        "structural_budget": {
            "expensive_fixture_starts": 0,
            "docker_harness": ["rust-harness"] if harness else [],
        },
        "timing_policy": "report-only until clean-load/work budgets are calibrated",
    }


def fixture_paths(plan):
    return (
        plan["changed_paths"]
        if plan.get("fixture_selection") == "changed"
        else None
    )


def commands(
    base,
    directory=None,
    host=True,
    changed=None,
    start=None,
    crates=False,
    harness=False,
    lint_compile_only=False,
):
    # Argument vectors only; local execution and Actions use this same table.
    return {
        "ci-fixtures": [
            sys.executable,
            "scripts/ci/fixtures.py",
            *(["--changed", *changed] if changed is not None else []),
        ],
        "policy": ["scripts/check-repo-policy.py"],
        # Vale, and ast-grep's rules, through reviewdog for the rules with a backlog (.vale.ini, sgconfig.yml), which
        # fail only on the lines added since TNTMUX_CI_BASE. The commands leave the base out, so a push to main can
        # reuse its pull request's pass.
        "prose": ["scripts/ci/lint.py", "prose"],
        "code": ["scripts/ci/lint.py", "code"],
        # lychee over every Markdown link to a file or a heading, offline (lychee.toml): the tree's and the export's.
        "links": ["scripts/ci/lint.py", "links"],
        "python-format": ["scripts/ci/lint.py", "python-format"],
        "shell-format": ["scripts/ci/lint.py", "shell-format"],
        "markdown-format": ["scripts/ci/lint.py", "markdown-format"],
        "workflow-security": ["scripts/ci/check-workflows.sh"],
        "kotlin-format": [sys.executable, "scripts/ci/kotlin_format.py"],
        "policy-fixtures": ["scripts/test-repo-policy.py"],
        # scripts/ and each folder in it, one level down, found rather than listed.
        "shellcheck": [
            "shellcheck",
            *sorted(
                str(p.relative_to(ROOT))
                for folder in (
                    ROOT / "scripts",
                    *(d for d in (ROOT / "scripts").iterdir() if d.is_dir()),
                )
                for p in folder.glob("*.sh")
            ),
        ],
        "emulator-lock-fixtures": ["scripts/android/test-emulator-lock.py"],
        "emulator-lifecycle-fixtures": [
            "scripts/android/test-emulator-lifecycle.py"
        ],
        "kotlinc-cache-fixtures": ["scripts/jvm/test-compiler-cache.sh"],
        "fmt": ["cargo", "fmt", "--all", "--check"],
        # Lint both transports (tntmux-ffi enables transport-russh across the workspace).
        "logic-clippy": ["scripts/ci/lint.py", "clippy"],
        # Every test that needs nothing outside the build; the rest report as ignored (rust_targets.py).
        "logic-default": [
            "cargo",
            "test",
            "-p",
            "tntmux-core",
            "--features",
            "desktop-tools",
            "--locked",
        ],
        "deny": ["cargo", "deny", "--locked", "check"],
        "source-patch-provenance": [
            sys.executable,
            "scripts/ci/source_patches.py",
            "verify",
        ],
        # Every host test under JaCoCo, with device test compilation, Android Lint, dependency analysis, and binding
        # checks in the same Gradle run.
        "host-coverage": [
            "bash",
            "scripts/android/run-coverage.sh",
            "host",
            "--lint",
        ],
        # Its own instrumented target (scripts/ci/rust_coverage.py). The plain
        # tests' report; with the harness, also every test's.
        "rust-coverage": [
            "bash",
            "scripts/ci/run-rust-coverage.sh",
            str(Path(directory or ".") / "coverage"),
        ],
        "rust-harness": [
            "bash",
            "scripts/ci/run-rust-coverage.sh",
            "--harness",
            str(Path(directory or ".") / "coverage"),
        ],
        "android-lint": [
            "bash",
            "scripts/android/run-lint.sh",
            *(["--compile-only"] if lint_compile_only else []),
        ],
        "r8-unused": ["bash", "scripts/android/run-r8-unused.sh"],
        "binding-fixtures": [
            sys.executable,
            "scripts/dev/check-binding-fixture.py",
        ],
        "macos-test": [sys.executable, "scripts/macos/ci-test.py"],
        # The change's own lines, and the totals and critical modules against their floors (docs/coverage.md).
        "coverage": [
            sys.executable,
            "scripts/ci/coverage_gate.py",
            "check",
            "--since",
            start or base,
            *(
                [
                    "--kotlin",
                    str(Path(directory or ".") / "coverage/kotlin.xml"),
                ]
                if host
                else []
            ),
            *(
                [
                    "--rust",
                    str(Path(directory or ".") / "coverage/rust-plain.json"),
                ]
                if crates
                else []
            ),
            *(
                ["--rust", str(Path(directory or ".") / "coverage/rust.json")]
                if harness
                else []
            ),
            "--out",
            str(Path(directory or ".") / "coverage"),
        ],
        "paste-contract-faults": ["bash", "scripts/jvm/run-paste-faults.sh"],
        "feedback-budget": [
            sys.executable,
            __file__,
            "budget",
            "--base",
            base,
            "--directory",
            str(directory),
        ],
    }


def plan_commands(plan, directory):
    selected = plan["selected"]
    return commands(
        plan["base"],
        directory,
        "host-coverage" in selected,
        fixture_paths(plan),
        plan.get("diff_start"),
        "rust-coverage" in selected or "rust-harness" in selected,
        "rust-harness" in selected,
        bool(plan.get("android_lint_compile_only")),
    )


def structural_ratchet(directory, plan):
    records = [
        json.loads(p.read_text()) for p in (directory / "phases").glob("*.json")
    ]
    top = [p["id"] for p in records if p["parent"] is None]
    executed = to_run(plan)
    if sorted(top) != sorted(executed):
        raise ValueError("selected/executed phase inventory differs")
    forbidden = [
        p["id"]
        for p in records
        if p["id"] in FORBIDDEN or p["kind"] == "required-hold"
    ]
    if forbidden:
        raise ValueError(
            "feedback expensive-fixture budget exceeded: "
            + ", ".join(forbidden)
        )
    # The Docker harness's image is built only inside the phase the plan allows it in.
    invocations = {
        p.get("invocation"): p for p in records if p.get("invocation")
    }

    def outermost(record):
        while record.get("parent") in invocations:
            record = invocations[record["parent"]]
        return record["id"]

    allowed = plan.get("structural_budget", {}).get("docker_harness", [])
    docker = [
        p["id"]
        for p in records
        if p["id"].endswith(".harness-image") and outermost(p) not in allowed
    ]
    if docker:
        raise ValueError(
            "the Docker harness outside the phase the plan allows it in: "
            + ", ".join(docker)
        )
    run = json.loads((directory / "run.json").read_text())
    allocated = run["allocation"]["cpus"]
    if (
        not allocated
        or len(allocated) > allocation.CEILING
        or any(not set(p["affinity_cpus"]) <= set(allocated) for p in records)
    ):
        raise ValueError("feedback CPU allocation budget exceeded")
    if "host-coverage" in executed:
        gradle = [
            json.loads(p.read_text()) for p in directory.glob("gradle-*.json")
        ]
        if not gradle or any(not receipt.get("complete") for receipt in gradle):
            raise ValueError(
                "host coverage needs a successful Gradle task receipt"
            )
        cross = sorted(
            {
                task
                for receipt in gradle
                for task in receipt.get("tasks", {})
                if task.rsplit(":", 1)[-1].startswith(CROSS_BUILD)
            }
        )
        if cross:
            raise ValueError(
                "the host lane cross-built the Rust library for Android: "
                + ", ".join(cross)
            )
    print(
        "Structural budget passed: zero instrumented expensive fixture phases/holds (no emulator "
        "or device suite); the plan allows the Docker harness inside: "
        + (
            ", ".join(
                plan.get("structural_budget", {}).get("docker_harness", [])
            )
            or "nothing"
        )
    )
    print(
        f"CPU allocation budget passed: at most {allocation.CEILING} inherited CPUs; selected host JVMs use its worker limit"
    )


REPORTS = {"host-coverage": ("kotlin.xml",), **rust_feedback.REPORTS}


def reports_for(phases):
    return sorted({name for phase in phases for name in REPORTS.get(phase, ())})


def reuse_summary(plan):
    reused = plan.get("reused", {})
    text = ""
    if reused.get("phases") and not plan.get("previous_merge"):
        text = (
            "Reused, passed by the pull request's run of this same tree ("
            + reused["commit"]
            + ", "
            + reused["run"]
            + "): "
            + ", ".join(reused["phases"])
            + ".\n\n"
        )
    if proof := reused.get("rust"):
        text += (
            f"Reused {proof['inputs']['phase']} from Actions run {proof['run_id']}, attempt {proof['attempt']} "
            f"(merge {proof['commit']}, {proof['run']}).\n\n"
        )
    return text


def render(plan):
    return (
        "## Required feedback selection\n\n"
        + "Categories: "
        + ", ".join(plan["categories"] or ["no changed paths"])
        + ".\n\n"
        + "Selected: "
        + ", ".join(plan["selected"])
        + ".\n\n"
        + (
            "Compared merge trees since "
            + plan["previous_merge"]
            + ". Patch coverage starts at "
            + plan["diff_start"]
            + ".\n\n"
            if plan.get("previous_merge")
            else ""
        )
        + reuse_summary(plan)
        + "Executing: "
        + ", ".join(to_run(plan))
        + ".\n\n"
        + (
            "Run instrumented by "
            + (
                "rust-harness"
                if "rust-harness" in plan["selected"]
                else "rust-coverage"
            )
            + ": "
            + ", ".join(plan["run_by_rust_coverage"])
            + ".\n\n"
            if plan.get("run_by_rust_coverage")
            else ""
        )
        + "Deferred (NOT passed): "
        + ", ".join(p["id"] for p in plan["deferred"])
        + ".\n\n"
        + (
            "Checks left to the main push, as this change is documentation only (NOT passed): "
            + ", ".join(plan["left_to_main"])
            + ".\n\n"
            if plan.get("left_to_main")
            else ""
        )
        + (
            "Fixture modules left to the main push (NOT passed): "
            + ", ".join(plan["deferred_fixtures"])
            + ".\n\n"
            if plan.get("deferred_fixtures")
            else ""
        )
        + "Full acceptance (the deferred phases above): acceptance.yml, nightly and by hand; "
        'a failed nightly is tracked in the "Nightly acceptance failing" issue.\n\n'
        + (
            'The live phases run in the live-host nightly instead, tracked in the "Nightly live tests '
            'failing" issue.\n\n'
            if any(
                p["reason"].startswith(LIVE_DEFERRAL) for p in plan["deferred"]
            )
            else ""
        )
        + "Wall time is report-only; coverage and zero-heavy-fixture structural budgets are enforced.\n"
    )


def execute(plan):
    with allocation.scope() as allocated:
        return execute_allocated(plan, allocated)


def run(plan):
    return execute(plan)


# Beside the Gradle run in the phase pool: the Rust checks, on CI's Cargo target (the Gradle run's has its own).
POOLED = ["logic-clippy", "logic-default", "deny"]


def execution_groups(selected):
    # Fail pin/floor checks before executing dependencies. The remaining cheap checks are read-only/isolated
    # fixtures, and they and the Rust checks may overlap the one Gradle run, which starts first.
    preflight = [p for p in ("policy", "kotlin-format") if p in selected]
    parallel = [
        p
        for p in selected
        if (p in CHEAP or p in POOLED) and p not in preflight
    ]
    # One Gradle run in the pool: two builds of one project would share its outputs and project cache.
    gradle = next(
        ([p] for p in ("host-coverage", "android-lint") if p in selected), []
    )
    return preflight, gradle + parallel


def restore_reports(plan, directory):
    """Copy only the reports of reused phases. Pruning an artifact between selection and execution reruns its phase."""
    reused = plan.get("reused", {})
    for phase in list(reused.get("phases", [])):
        if phase not in REPORTS:
            continue
        dest = directory / "coverage"
        dest.mkdir(exist_ok=True)
        try:
            for name in REPORTS[phase]:
                shutil.copyfile(
                    measure.state_root() / reused["run"] / "coverage" / name,
                    dest / name,
                )
        except FileNotFoundError:
            reused["phases"].remove(phase)
            if "coverage" in reused["phases"]:
                reused["phases"].remove("coverage")
            if phase in rust_feedback.REPORTS:
                reused.pop("rust", None)
    if proof := reused.get("rust"):
        measure.write_json(directory / "rust-proof.json", proof)


def execute_allocated(plan, allocated):
    directory = measure.initialize(None)
    build_cache.configure(directory)
    restore_reports(plan, directory)
    selected = to_run(plan)
    run = json.loads((directory / "run.json").read_text())
    run["inventory"] = {"phases": selected}
    run["allocation"] = allocated
    measure.write_json(directory / "run.json", run)
    measure.write_json(directory / "selection.json", plan)
    text = render(plan)
    print(text, flush=True)
    print("Evidence: " + str(directory), flush=True)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as stream:
            stream.write(text)
    result = 0
    try:
        preflight, independent = execution_groups(selected)
        for phase in preflight:
            result = measure.run_phase(
                directory, phase, plan_commands(plan, directory)[phase]
            )
            if result:
                break
        if not result:
            result = phase_pool.run(
                directory,
                independent,
                plan_commands(plan, directory),
                min(2, allocated["workers"]),
            )
        for phase in selected:
            if result:
                break
            if phase in independent or phase in preflight:
                continue
            result = measure.run_phase(
                directory, phase, plan_commands(plan, directory)[phase]
            )
            if result:
                break
            if (
                phase in rust_feedback.REPORTS
                and plan.get("event", {}).get("name") == "pull_request"
            ):
                rust_feedback.record(
                    ROOT,
                    directory,
                    phase,
                    plan_commands(plan, RUN)[phase],
                    plan,
                )
    finally:
        result = max(result, measure.summarize(directory))
    return result


# A placeholder run directory: commands that name their run's files compare equal across runs.
RUN = Path("<run>")


def to_run(plan):
    """The selected phases this run executes: all but those with reusable evidence."""
    reused = set(plan.get("reused", {}).get("phases", []))
    return [p for p in plan["selected"] if p not in reused]


def runs(root=None):
    """This runner's measured feedback runs (measure.py's records): each one's directory, run, plan, and summary. A run
    killed before it wrote its summary has an empty one, so it never counts as passed."""
    root = measure.state_root() if root is None else Path(root)
    for directory in sorted(root.glob("run-*")) if root.is_dir() else []:
        try:
            run, plan = (
                json.loads((directory / name).read_text())
                for name in ("run.json", "selection.json")
            )
        except (OSError, ValueError):
            continue
        try:
            summary = json.loads((directory / "summary.json").read_text())
        except (OSError, ValueError):
            summary = {}
        yield directory, run, plan, summary


def passed(run, summary):
    return (
        not run.get("dirty")
        and summary.get("complete") is True
        and not summary.get("errors")
    )


def event():
    """The GitHub event a run serves, recorded in its plan: only CI's own records are reused or diffed from, never a
    local run's or a scratch branch's push on the same runner."""
    return {
        "name": os.environ.get("GITHUB_EVENT_NAME"),
        "ref": os.environ.get("GITHUB_REF"),
        "run_id": os.environ.get("GITHUB_RUN_ID"),
        "attempt": os.environ.get("GITHUB_RUN_ATTEMPT"),
    }


def pull_request_run(tree, root=None):
    """The newest pull request run of this tree, if it passed every phase; otherwise None. A pull request's run tests
    GitHub's merge of it into main, so a squash merge of an up-to-date pull request pushes the same tree."""
    found = [
        (run.get("started_utc", ""), directory, plan, passed(run, summary))
        for directory, run, plan, summary in runs(root)
        if run.get("source_tree") == tree
        and plan.get("event", {}).get("name") == "pull_request"
    ]
    if not found:
        return None
    _, directory, plan, ok = max(found, key=lambda entry: entry[0])
    return (directory, plan) if ok else None


# Never reused: the structural budget checks this run, and deny's advisory database changes after the pull request's
# run passed.
NEVER_REUSED = {"feedback-budget", "deny"}


def reusable(plan, previous):
    """The push's phases that the earlier run passed with the same command."""
    ours, theirs = plan_commands(plan, RUN), plan_commands(previous, RUN)
    return [
        p
        for p in plan["selected"]
        if p not in NEVER_REUSED
        and p in previous["selected"]
        and ours[p] == theirs[p]
    ]


def with_evidence(plan, directory, previous, *, main_push):
    phases = set(reusable(plan, previous)) if main_push else set()
    reused = {"run": directory.name, "commit": previous["source_commit"]}
    for phase in rust_feedback.REPORTS:
        if phase not in plan["selected"]:
            continue
        proof = None
        if phase in previous["selected"] and (
            main_push or "unmapped" not in plan["categories"]
        ):
            proof = rust_feedback.matching(
                ROOT, directory, phase, plan_commands(plan, RUN)[phase]
            )
        if proof:
            phases.add(phase)
            reused["rust"] = proof
        else:
            phases.difference_update((phase, "coverage"))
    if (
        "host-coverage" in phases
        and not (directory / "coverage/kotlin.xml").is_file()
    ):
        phases.difference_update(("host-coverage", "coverage"))
    if phases:
        reused["phases"] = [p for p in plan["selected"] if p in phases]
        return dict(plan, reused=reused)
    return plan


def reuse(plan, root=None):
    """Carry forward the phases a PR of the main push's exact tree passed."""
    found = pull_request_run(plan["source_tree"], root)
    if found:
        _, previous = found
        if (
            not previous["event"].get("attempt")
            or attempt_conclusion(previous["event"]) == "success"
        ):
            return with_evidence(plan, *found, main_push=True)
    return plan


def attempt_conclusion(identity):
    """Actions can cancel a job even after it wrote its local summary. Check the recorded attempt."""
    if not identity.get("attempt"):
        return None
    endpoint = (
        "repos/{owner}/{repo}/actions/runs/"
        + identity["run_id"]
        + "/attempts/"
        + identity["attempt"]
    )
    try:
        conclusion = subprocess.check_output(
            ["gh", "api", endpoint, "--jq", ".conclusion"],
            cwd=ROOT,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=10,
        )
        return conclusion.strip()
    except (OSError, subprocess.SubprocessError):
        return None


def previous_pr(identity, root=None):
    ref = identity.get("ref") or ""
    if (
        identity["name"] != "pull_request"
        or not ref.startswith("refs/pull/")
        or not ref.endswith("/merge")
    ):
        return None
    candidates = (
        (run["started_utc"], directory, plan)
        for directory, run, plan, summary in runs(root)
        if plan.get("event", {}).get("name") == "pull_request"
        and plan["event"].get("ref") == ref
        and passed(run, summary)
    )
    for _, directory, previous in sorted(candidates, reverse=True):
        conclusion = attempt_conclusion(previous["event"])
        if conclusion is None:
            return None
        if conclusion == "success":
            tree = subprocess.run(
                ["git", "cat-file", "-e", previous["source_tree"] + "^{tree}"],
                cwd=ROOT,
                stderr=subprocess.DEVNULL,
            )
            return (directory, previous) if tree.returncode == 0 else None
    return None


def pr_plan(paths, base, start, identity, root=None):
    found = previous_pr(identity, root)
    if not found:
        return plan_for(paths, base, True, start)
    directory, previous = found
    plan = plan_for(
        paths, base, True, start, previous_tree=previous["source_tree"]
    )
    plan["previous_merge"] = previous["source_commit"]
    return with_evidence(plan, directory, previous, main_push=False)


def push_base(before, root=None):
    """Where a push diffs from: the nearest ancestor of the commit before it, that commit included, whose push run to
    main passed; [before] itself when no record has one. The changes of a push whose run failed, was cancelled or,
    still waiting, was replaced by the next push's, then run again."""
    if before == base_ref.ZERO:
        return before
    candidates = {
        run.get("source_commit")
        for _, run, plan, summary in runs(root)
        if plan.get("event", {}).get("name") == "push"
        and plan.get("event", {}).get("ref") == "refs/heads/main"
        and passed(run, summary)
    } - {None}
    if before in candidates:
        return before
    best = None
    for commit in candidates:
        if (
            subprocess.run(
                ["git", "merge-base", "--is-ancestor", commit, before],
                cwd=ROOT,
                stderr=subprocess.DEVNULL,
            ).returncode
            != 0
        ):
            continue
        distance = int(git("rev-list", "--count", commit + ".." + before))
        if best is None or distance < best[0]:
            best = (distance, commit)
    return best[1] if best else before


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("plan", "run", "budget"))
    parser.add_argument("--base", required=True)
    parser.add_argument("--directory", type=Path)
    parser.add_argument(
        "--diff-kind",
        choices=("pr", "push"),
        default="push"
        if os.environ.get("GITHUB_EVENT_NAME") == "push"
        else "pr",
    )
    args = parser.parse_args()
    os.chdir(ROOT)
    if args.action == "budget":
        if args.directory is None:
            raise ValueError("budget requires its evidence directory")
        structural_ratchet(
            args.directory,
            json.loads((args.directory / "selection.json").read_text()),
        )
        return 0
    raw = push_base(args.base) if args.diff_kind == "push" else args.base
    if raw != args.base:
        print(
            f"Diffed from {raw}, the last main commit whose push run passed, not {args.base}",
            flush=True,
        )
    # Resolved once: the phases receive the base commit and the diff's start, never the raw base.
    base = base_ref.resolve(raw)
    if base.fresh:
        print(
            f"Fresh history: nothing before {base.commit}; every path and line is new",
            flush=True,
        )
    pull_request = args.diff_kind == "pr" and not base.fresh
    paths = changed_paths(base.diff_start, pull_request)
    start = diff_start(base.diff_start, pull_request)
    identity = event()
    plan = (
        pr_plan(paths, base.commit, start, identity)
        if pull_request
        else plan_for(paths, base.commit, False, start)
    )
    plan["event"] = identity
    if args.diff_kind == "push" and not base.fresh:
        plan = reuse(plan)
    if args.action == "plan":
        print(json.dumps(plan, indent=2))
        return 0
    return run(plan)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        print("CI feedback failed: " + str(error), file=sys.stderr)
        raise SystemExit(1)
