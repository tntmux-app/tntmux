"""The ignored Rust tests are listed by what they need, and CI runs every one of them somewhere."""

from pathlib import Path
import re
import shlex
import tempfile
import tomllib
import unittest

import rust_targets

ROOT = rust_targets.ROOT
ACCEPTANCE = ROOT / ".github/workflows/acceptance.yml"
FEATURE = re.compile(r'^#!\[cfg\(feature = "([\w-]+)"\)\]', re.M)


def cargo_tests(workflow, phase):
    """The `cargo test` argument vectors of a workflow's steps whose measured phase is `phase`, or every
    step that turns the harness on when `phase` is None."""
    found = []
    for line in workflow.read_text().splitlines():
        step = re.search(
            r"measure\.py run (?:--require-env \w+ )?([\w.-]+) -- (cargo test .*)$",
            line,
        )
        if step and (
            step.group(1) == phase
            or (phase is None and "TNTMUX_DOCKER_HARNESS=1 " in line)
        ):
            found.append(shlex.split(step.group(2)))
    return found


def selected(argv):
    """The (package, target) pairs a `cargo test` argument vector names; a package with no --test, all of it."""
    package = argv[argv.index("-p") + 1]
    end = argv.index("--") if "--" in argv else len(argv)
    named = [argv[i + 1] for i, arg in enumerate(argv[:end]) if arg == "--test"]
    return {(package, name) for name in named} or {(package, None)}


def required_features(package, name):
    crate = ROOT / "crates" / package
    manifest = tomllib.loads((crate / "Cargo.toml").read_text())
    features = {
        feature
        for target in manifest.get("test", [])
        if target["name"] == name
        for feature in target.get("required-features", [])
    }
    gate = FEATURE.search(
        (ROOT / rust_targets.target_source(ROOT, package, name)).read_text()
    )
    if gate:
        features.add(gate.group(1))
    return features


def cargo_features(argv):
    return (
        set(re.split(r"[,\s]+", argv[argv.index("--features") + 1]))
        if "--features" in argv
        else set()
    )


def check_features(case, argv):
    """A command enables the Cargo features of each test target it names."""
    for package, name in selected(argv):
        if name is not None:
            case.assertLessEqual(
                required_features(package, name), cargo_features(argv), argv
            )


def check_harness_steps(case, workflow):
    """Every harness target runs in a step that turns the harness on and includes its ignored tests."""
    steps = cargo_tests(workflow, None)
    case.assertTrue(steps)
    covered = set()
    for argv in steps:
        case.assertIn("--include-ignored", argv[argv.index("--") :])
        check_features(case, argv)
        covered |= selected(argv)
    for package, names in rust_targets.HARNESS.items():
        for name in names:
            case.assertTrue(
                {(package, name), (package, None)} & covered, (package, name)
            )


def check_local_tmux_step(case, workflow):
    """The nightly's local-tmux step names the listed targets, as a pull request's rust-coverage does."""
    runs = cargo_tests(workflow, "local-tmux")
    case.assertEqual(1, len(runs))
    case.assertEqual(
        {
            (package, name)
            for package, names in rust_targets.LOCAL_TMUX.items()
            for name in names
        },
        selected(runs[0]),
    )
    case.assertIn("--include-ignored", runs[0][runs[0].index("--") :])
    case.assertIn("--locked", runs[0])
    check_features(case, runs[0])


class RustTargetTests(unittest.TestCase):
    def test_the_lists_match_the_sources_and_no_target_mixes_kinds(self):
        found = rust_targets.scan()
        targets = {
            target: kinds
            for target, kinds in found.items()
            if target[1] is not None
        }
        for kind, listed in rust_targets.KINDS.items():
            with self.subTest(kind=kind):
                self.assertEqual(
                    {
                        (package, name)
                        for package, names in listed.items()
                        for name in names
                    },
                    {
                        target
                        for target, kinds in targets.items()
                        if kind in kinds
                    },
                )
        for target, kinds in found.items():
            with self.subTest(target=target):
                # Every ignore names its kind; --include-ignored on a target never pulls in another kind.
                self.assertNotIn(None, kinds)
                self.assertEqual(1, len(kinds), kinds)
                # Steps include whole packages' ignored tests, so a crate's own sources ignore none.
                self.assertIsNotNone(
                    target[1], "an ignored test outside a test target's file"
                )
        self.assertEqual(
            {"live"}, set().union(*found.values()) - set(rust_targets.KINDS)
        )

    def test_the_scan_sees_every_ignore_form(self):
        cases = {
            '#[ignore = "harness: x"]': {"harness"},
            '#[ignore =\n    "live: x"]': {"live"},
            "#[ignore]": {None},
            '#[ignore = "no kind"]': {None},
            '#[ignore = "other: x"]': {None},
            '#[cfg_attr(unix, ignore = "live: x")]': {None},
            '#[ignore = r"harness: x"]': {None},
            "/// a `#[ignore]` in a comment\nfn f() {}": set(),
        }
        for text, kinds in cases.items():
            with self.subTest(text=text):
                self.assertEqual(kinds, rust_targets.kinds(text))

    def test_the_nightly_runs_every_harness_target_with_its_ignored_tests(self):
        check_harness_steps(self, ACCEPTANCE)

    def test_the_nightly_runs_the_local_tmux_targets_with_their_ignored_tests(
        self,
    ):
        check_local_tmux_step(self, ACCEPTANCE)

    def test_a_pull_requests_workspace_run_builds_every_listed_target_with_its_features(
        self,
    ):
        arguments = cargo_features(rust_targets.COVERAGE_CARGO_ARGS)
        ffi = tomllib.loads((ROOT / "crates/tntmux-ffi/Cargo.toml").read_text())
        core_features = ffi["dependencies"]["tntmux-core"].get("features", [])
        enabled = arguments | {
            f"tntmux-core/{feature}" for feature in core_features
        }
        for listed in rust_targets.KINDS.values():
            for package, names in listed.items():
                for name in names:
                    with self.subTest(package=package, target=name):
                        self.assertLessEqual(
                            {
                                f"{package}/{feature}"
                                for feature in required_features(package, name)
                            },
                            enabled,
                        )

    def test_isolated_harness_targets_partition_harness_cleanly(self):
        all_harness = rust_targets.target_pairs(rust_targets.HARNESS)
        parallel = rust_targets.harness_targets(isolated=False)
        isolated = rust_targets.harness_targets(isolated=True)
        self.assertEqual(
            rust_targets.target_pairs(rust_targets.HARNESS_ISOLATED),
            isolated,
        )
        self.assertTrue(isolated)
        self.assertTrue(set(isolated).isdisjoint(parallel))
        self.assertEqual(set(all_harness), set(parallel) | set(isolated))
        self.assertIn(("tntmux-core", "transport_russh_soak"), isolated)
        self.assertNotIn(("tntmux-core", "transport_russh_soak"), parallel)

    def test_jvm_coverage_cargo_args_adds_bindgen_feature(self):
        plain = rust_targets.coverage_cargo_args(False)
        with_jvm = rust_targets.coverage_cargo_args(True)
        self.assertEqual(rust_targets.COVERAGE_CARGO_ARGS, plain)
        self.assertEqual(
            cargo_features(plain) | {"tntmux-ffi/bindgen"},
            cargo_features(with_jvm),
        )

    def test_scan_maps_directory_targets_and_rejects_helper_dirs(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = root / "crates/tntmux-core/tests"
            (tests / "harness_openssh").mkdir(parents=True)
            (tests / "harness_openssh/main.rs").write_text("mod sub;\n")
            (tests / "harness_openssh/sub.rs").write_text(
                '#[test]\n#[ignore = "harness: x"]\nfn t() {}\n'
            )
            (tests / "helper_only").mkdir(parents=True)
            (tests / "helper_only/mod.rs").write_text(
                '#[test]\n#[ignore = "harness: y"]\nfn bad() {}\n'
            )
            self.assertEqual(
                {
                    ("tntmux-core", "harness_openssh"): {"harness"},
                    ("tntmux-core", None): {"harness"},
                },
                rust_targets.scan(root),
            )

    def test_harness_test_modules_resolves_directory_target_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = root / "crates/tntmux-core/tests"
            (tests / "harness_openssh").mkdir(parents=True)
            (tests / "enter_gap_support").mkdir(parents=True)
            (tests / "harness_openssh/main.rs").write_text(
                '#[path = "../enter_gap_support/mod.rs"]\n'
                "mod enter_gap_support;\n"
                "mod sub;\n"
            )
            (tests / "harness_openssh/sub.rs").write_text(
                "use crate::enter_gap_support;\n"
            )
            (tests / "enter_gap_support/mod.rs").write_text("pub fn ok() {}\n")
            modules = list(rust_targets.harness_test_modules(root))
            self.assertNotIn(None, modules)
            self.assertIn("crates/tntmux-core/tests/harness_openssh/", modules)
            self.assertIn(
                "crates/tntmux-core/tests/harness_openssh/sub.rs", modules
            )
            self.assertIn(
                "crates/tntmux-core/tests/enter_gap_support/mod.rs", modules
            )
            self.assertIn(
                "crates/tntmux-core/tests/enter_gap_support/", modules
            )

    def test_harness_test_modules_flags_alternate_lookup_in_directory_submodule(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = root / "crates/tntmux-core/tests"
            (tests / "harness_openssh").mkdir(parents=True)
            (tests / "harness_openssh/main.rs").write_text("mod sub;\n")
            (tests / "harness_openssh/sub.rs").write_text(
                '#[path = "../../outside.rs"] mod bad;\n'
            )
            modules = list(rust_targets.harness_test_modules(root))
            self.assertIn(None, modules)

    def test_harness_test_modules_rejects_repo_root_path_targets(self):
        for target in ("../../../..", "../../../../mod.rs"):
            with (
                self.subTest(target=target),
                tempfile.TemporaryDirectory() as directory,
            ):
                root = Path(directory)
                tests = root / "crates/tntmux-core/tests"
                (tests / "harness_openssh").mkdir(parents=True)
                (tests / "harness_openssh/main.rs").write_text(
                    f'#[path = "{target}"]\nmod root_escape;\n'
                )
                modules = list(rust_targets.harness_test_modules(root))
                self.assertEqual([None], modules)


if __name__ == "__main__":
    unittest.main()
