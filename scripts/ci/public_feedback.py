"""Assign the feedback plan to separate public CI jobs and check their results."""

import argparse
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import sys

import allocation
import base_ref
import build_cache
import feedback
import fixtures
import measure


LANES = {
    "policy": {
        "policy",
        "prose",
        "code",
        "links",
        "python-format",
        "shell-format",
        "markdown-format",
        "ci-fixtures",
        "policy-fixtures",
        "shellcheck",
        "kotlin-format",
        "source-patch-provenance",
        "emulator-lock-fixtures",
        "emulator-lifecycle-fixtures",
        "kotlinc-cache-fixtures",
        "workflow-security",
    },
    "rust": {
        "fmt",
        "logic-clippy",
        "logic-default",
        "deny",
        "rust-coverage",
        "rust-harness",
        "paste-contract-faults",
    },
    "android_host": {"host-coverage"},
    "android_lint": {"android-lint"},
    "android_apk": {"android-apk"},
    "binding_fixtures": {"binding-fixtures"},
    "android_r8": {"r8-unused"},
    "macos": {"macos-test"},
}
RUST_DEBUGINFO_ENV = ("CARGO_PROFILE_DEV_DEBUG", "CARGO_PROFILE_TEST_DEBUG")
RUST_LIBRARY_PROPERTIES = "android/ffi/rust-library.properties"
CROSS_CHECK_ABI = "arm64-v8a"
FULL_APK_PREFIXES = (
    "crates/tntmux-ffi/",
    "android/ffi/",
    "patches/",
    "third_party/crates/",
    ".cargo/",
    "scripts/toolchain/",
)
# Inputs that upgrade a selected `host-coverage` or `android-lint` run to
# `full` APK assembly; standalone tooling edits such as `scripts/ci/policy.py`
# stay on the fast `policy` lane unless paired with an Android or Rust change.
FULL_APK_FILES = {
    "Cargo.toml",
    "Cargo.lock",
    "rust-toolchain.toml",
    "scripts/android/run-lint.sh",
    "scripts/ci/patch_series.py",
    "scripts/ci/policy.py",
}


def _full_apk_input(path):
    if feedback.documentation_path(path) or feedback.rust_test_only(path):
        return False
    return (
        feedback.r8_input(path)
        or path.startswith(FULL_APK_PREFIXES)
        or (
            path.startswith("crates/")
            and not path.startswith("crates/tntmux-vt/")
            and PurePosixPath(path).name in {"Cargo.toml", "build.rs"}
        )
        or path in FULL_APK_FILES
    )


def apk_mode(plan):
    """Return the `android_apk` lane mode: `full`, `cross-check`, or `none`."""
    selected = set(plan["selected"])
    if not ({"host-coverage", "android-lint"} & selected):
        return "none"
    categories = set(plan["categories"])
    paths = plan["changed_paths"]
    if (
        not plan.get("pull_request", False)
        or "unmapped" in categories
        or "toolchain" in categories
        or any(_full_apk_input(path) for path in paths)
    ):
        return "full"
    if any(
        feedback.category(path) == "rust"
        and not feedback.rust_test_only(path)
        and not path.startswith("crates/tntmux-vt/")
        for path in paths
    ):
        return "cross-check"
    return "none"


def rust_cross_check_command(root=None):
    """Return the arm64-v8a cargo-ndk command matching `rust-library.properties`."""
    props_path = (
        feedback.ROOT if root is None else Path(root)
    ) / RUST_LIBRARY_PROPERTIES
    props = {}
    for raw_line in props_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        props[key.strip()] = value.strip()
    abis = props.get("abis", "").split()
    if CROSS_CHECK_ABI not in abis:
        raise ValueError(
            f"{RUST_LIBRARY_PROPERTIES} does not list {CROSS_CHECK_ABI}"
        )
    build_args = props.get("build", "").split()
    if not build_args:
        raise ValueError(f"{RUST_LIBRARY_PROPERTIES} has no build arguments")
    return ["cargo", "ndk", "-t", CROSS_CHECK_ABI, *build_args]


def prepare(base, pull_request):
    resolved = base_ref.resolve(base)
    pull_request = pull_request and not resolved.fresh
    paths = feedback.changed_paths(resolved.diff_start, pull_request)
    start = feedback.diff_start(resolved.diff_start, pull_request)
    return feedback.plan_for(
        paths, resolved.commit, pull_request, start, using_pins=True
    )


def lanes_for(plan):
    selected = set(plan["selected"]) - {"feedback-budget", "coverage"}
    if "host-coverage" in selected:
        selected.add("android-lint")
    if apk_mode(plan) != "none":
        selected.add("android-apk")
    if not (LANES["rust"] - {"fmt"}) & selected and not any(
        Path(path).name in {"rustfmt.toml", ".rustfmt.toml"}
        for path in plan["changed_paths"]
    ):
        selected.discard("fmt")
    unmapped = selected - set.union(*LANES.values())
    if unmapped:
        raise ValueError(f"public CI has no job for {sorted(unmapped)}")
    return {lane: selected & phases for lane, phases in LANES.items()}


def plan_outputs(plan):
    lanes = lanes_for(plan)
    policy = lanes["policy"]
    rust = lanes["rust"]
    policy_fixtures = (
        fixtures.modules(feedback.fixture_paths(plan))
        if "ci-fixtures" in policy
        else []
    )
    return {
        **{lane: bool(phases) for lane, phases in lanes.items()},
        "android_apk_mode": apk_mode(plan),
        "policy_shellcheck": "shellcheck" in policy,
        "policy_formatter": "kotlin-format" in policy,
        "policy_signing": bool(fixtures.SIGNING.intersection(policy_fixtures)),
        "policy_jdk": "kotlin-format" in policy
        or bool(
            (fixtures.SIGNING | fixtures.WRAPPER).intersection(policy_fixtures)
        ),
        "policy_rust": "test_build_reuse.py" in policy_fixtures,
        "rust_jdk": bool({"rust-harness", "paste-contract-faults"} & rust),
        "rust_compiler": bool(rust - {"paste-contract-faults"}),
        "rust_deny": "deny" in rust,
        "rust_coverage": bool({"rust-coverage", "rust-harness"} & rust),
    }


def _require_gradle_tasks(directory, required):
    passed = set()
    for path in directory.glob("gradle-*.json"):
        receipt = json.loads(path.read_text())
        if receipt["complete"]:
            passed.update(
                task
                for task, outcome in receipt["tasks"].items()
                if outcome in {"EXECUTED", "UP-TO-DATE", "FROM-CACHE"}
            )
    if missing := required - passed:
        raise ValueError(
            "Public Android build lacks a successful Gradle task: "
            + ", ".join(sorted(missing))
        )


def require_android_lint(directory):
    _require_gradle_tasks(
        directory,
        {
            ":app:compileCoverageAndroidTestKotlin",
            ":core:keyvault:compileCoverageAndroidTestKotlin",
            ":core:secrets:compileCoverageAndroidTestKotlin",
        },
    )


def require_android_assembly(directory):
    _require_gradle_tasks(
        directory,
        {
            ":app:checkCoverageIsolation",
            ":app:assembleDebug",
            ":app:packageDebug",
            ":ffi:rustJniLibsDebug",
        },
    )


def run_lane(plan, lane, output):
    phases = lanes_for(plan)[lane]
    if not phases:
        raise ValueError(f"public CI selected no phases for {lane}")
    # Validate policy before running tooling, then keep the plan's phase order.
    order = [
        "policy",
        "kotlin-format",
        *plan["selected"],
        "android-lint",
        "android-apk",
    ]
    selected = list(dict.fromkeys(phase for phase in order if phase in phases))
    if set(selected) != phases:
        raise ValueError(f"incomplete {lane} phase order")
    mode = apk_mode(plan)
    if lane == "android_apk":
        expected_mode = os.environ.get("TNTMUX_CI_ANDROID_APK_MODE")
        if expected_mode is not None and expected_mode != mode:
            raise ValueError(
                f"android_apk mode mismatch: workflow passed {expected_mode!r}, "
                f"plan selected {mode!r}"
            )
    with allocation.scope() as allocated:
        directory = measure.initialize(None)
        build_cache.configure(directory)
        measure.write_json(directory / "selection.json", plan)
        run = json.loads((directory / "run.json").read_text())
        run["inventory"] = {"phases": selected}
        run["allocation"] = allocated
        measure.write_json(directory / "run.json", run)
        commands = feedback.plan_commands(plan, directory)
        # Public CI splits host coverage, Android Lint, and debug APK assembly into parallel jobs.
        commands["host-coverage"].remove("--lint")
        if "android-apk" in selected:
            commands["android-apk"] = (
                rust_cross_check_command()
                if mode == "cross-check"
                else [
                    "bash",
                    "scripts/android/run-lint.sh",
                    "--assemble-only",
                ]
            )
        previous_debug = {}
        if lane == "rust":
            # Keep line tables for panics and coverage while shrinking debuginfo
            # in CI test binaries.
            for key in RUST_DEBUGINFO_ENV:
                previous_debug[key] = os.environ.get(key)
                if not previous_debug[key]:
                    os.environ[key] = "line-tables-only"
        result = 0
        try:
            for phase in selected:
                result = measure.run_phase(directory, phase, commands[phase])
                if result:
                    break
            if not result:
                if "android-lint" in selected:
                    require_android_lint(directory)
                if "android-apk" in selected and mode == "full":
                    require_android_assembly(directory)
                feedback.structural_ratchet(
                    directory, dict(plan, selected=selected)
                )
        finally:
            for key, value in previous_debug.items():
                if value is None:
                    os.environ.pop(key, None)
                else:
                    os.environ[key] = value
            result = max(result, measure.summarize(directory))
        if not result and output:
            output.mkdir(parents=True, exist_ok=True)
            for report in feedback.reports_for(phases):
                shutil.copyfile(
                    directory / "coverage" / report, output / report
                )
        return result


def failures(plan, needs):
    expected = {lane: bool(phases) for lane, phases in lanes_for(plan).items()}
    expected["select"] = True
    failed = []
    for job, required in expected.items():
        result = needs.get(job, {}).get("result")
        wanted = "success" if required else "skipped"
        if result != wanted:
            failed.append(
                f"{job}: expected {wanted}, got {result or 'no result'}"
            )
    return failed


def gate(plan, needs, reports):
    failed = failures(plan, needs)
    if failed:
        print("\n".join(failed), file=sys.stderr)
        return 1
    expected = feedback.reports_for(set.union(*lanes_for(plan).values()))
    if not expected:
        return 0
    if reports is None:
        raise ValueError("the selected coverage lanes must supply reports")
    command = [
        sys.executable,
        "scripts/ci/coverage_gate.py",
        "check",
        "--since",
        plan["diff_start"],
    ]
    for name in expected:
        option = "--kotlin" if name == "kotlin.xml" else "--rust"
        job = "android_host" if option == "--kotlin" else "rust"
        command.extend((option, str(reports / f"{job}-coverage" / name)))
    os.execv(command[0], command)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("plan", "run", "gate"))
    parser.add_argument("--lane", choices=LANES)
    parser.add_argument("--coverage", type=Path)
    args = parser.parse_args()
    os.chdir(feedback.ROOT)
    pull_request = os.environ.get("GITHUB_EVENT_NAME") == "pull_request"
    plan = prepare(os.environ["TNTMUX_CI_BASE"], pull_request)
    if args.action == "plan":
        print(json.dumps(lanes_for(plan), default=sorted, indent=2))
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as stream:
            for key, value in plan_outputs(plan).items():
                encoded = (
                    str(value).lower()
                    if isinstance(value, bool)
                    else str(value)
                )
                stream.write(f"{key}={encoded}\n")
        return 0
    if args.action == "run":
        if args.lane is None:
            parser.error("run requires --lane")
        return run_lane(plan, args.lane, args.coverage)
    return gate(plan, json.loads(os.environ["TNTMUX_CI_NEEDS"]), args.coverage)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (KeyError, OSError, ValueError) as error:
        print(f"Public CI: {error}", file=sys.stderr)
        raise SystemExit(1)
