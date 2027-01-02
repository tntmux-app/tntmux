"""The coverage gate (coverage_gate.py): Codecov's count of a change's lines, and the floors."""

import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import coverage_gate as gate

PACKAGE = "com/tntmux/feature/hosts"
HOSTS = f"{gate.KOTLIN}/{PACKAGE}"
COMMITTED = Path(__file__).resolve().parents[2] / gate.FLOORS


def line(number, ci, mi=0, cb=0, mb=0):
    return f'<line nr="{number}" mi="{mi}" ci="{ci}" mb="{mb}" cb="{cb}"/>'


def counter(kind, covered, missed):
    return f'<counter type="{kind}" missed="{missed}" covered="{covered}"/>'


def jacoco(files):
    """A JaCoCo XML report: {(package, name): (lines, (line covered, missed), (branch covered, missed) or None)}."""
    body = []
    for (package, name), (lines, lines_counter, branches) in sorted(
        files.items()
    ):
        counters = counter("LINE", *lines_counter) + (
            counter("BRANCH", *branches) if branches else ""
        )
        body.append(
            f'<package name="{package}"><sourcefile name="{name}">{"".join(lines)}{counters}'
            f"</sourcefile></package>"
        )
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><!DOCTYPE report PUBLIC '
        '"-//JACOCO//DTD Report 1.1//EN" "report.dtd"><report name="coverage">'
        + "".join(body)
        + "</report>"
    )


def floors(patch_percent=90, total=None, critical=None):
    return {
        "schema_version": 2,
        "patch": patch_percent,
        "kotlin": {
            "total": total or {"line": 50, "branch": 50},
            "critical": critical
            if critical is not None
            else {HOSTS: {"line": 50, "branch": 50}},
        },
    }


CORE = "crates/tntmux-core/src"
FFI = "crates/tntmux-ffi/src/lib.rs"
VT = "crates/tntmux-vt/src/lib.rs"


def rust_report(files, harness=False, jvm=None):
    """rust_coverage.py's report: {path: (hit lines, missed lines, (region covered, total))}. Adds one
    covered line each for FFI and VT so every measured crate appears. The plain tests' unless harness."""
    jvm = harness if jvm is None else jvm
    files = {FFI: ([1], [], (1, 1)), VT: ([1], [], (1, 1)), **files}
    return {
        "schema_version": 2,
        "compiler": "1.99.0",
        "harness": harness,
        "jvm": jvm,
        "llvm": "23.1.1",
        "scope": "",
        "files": {
            path: {
                "lines": [len(hit), len(hit) + len(missed)],
                "regions": list(regions),
                "hit": hit,
                "missed": missed,
            }
            for path, (hit, missed, regions) in files.items()
        },
    }


def rust_floors(total=None, critical=None):
    return {
        "total": total or {"line": 50, "region": 50},
        "critical": critical
        if critical is not None
        else {f"{CORE}/keys.rs": {"line": 50, "region": 50}},
    }


class Repo:
    """A git repository with the app's source root, its floors file, and a JaCoCo report beside it."""

    def __init__(self, root):
        self.root = root
        self.git("init", "-q")
        (root / gate.KOTLIN / PACKAGE).mkdir(parents=True)

    def git(self, *args):
        return subprocess.check_output(
            [
                "git",
                "-C",
                str(self.root),
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                *args,
            ],
            text=True,
        ).strip()

    def source(self, name, lines, package=PACKAGE):
        path = self.root / gate.KOTLIN / package / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            f"package {package.replace('/', '.')}\n"
            + "".join(f"{text}\n" for text in lines)
        )
        return path

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")


class GateTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Repo(Path(temp.name))
        self.report = self.repo.root / "kotlin.xml"
        self.floors = self.repo.root / "floors.json"
        self.floors.write_text(json.dumps(floors()))
        for name, value in (
            ("ROOT", self.repo.root),
            ("FLOORS", str(self.floors)),
        ):
            patcher = patch.object(gate, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def check(self, since, files, crates=None):
        """crates: one crates report, or a list of them."""
        if files is not None:
            self.report.write_text(jacoco(files))
        reports = (
            []
            if crates is None
            else crates
            if isinstance(crates, list)
            else [crates]
        )
        for index, report in enumerate(reports):
            (self.repo.root / f"rust-{index}.json").write_text(
                json.dumps(report)
            )
        args = type(
            "Args",
            (),
            {
                "kotlin": self.report if files is not None else None,
                "since": since,
                "rust": [
                    self.repo.root / f"rust-{index}.json"
                    for index in range(len(reports))
                ],
                "out": self.repo.root / "out",
            },
        )
        with contextlib.redirect_stdout(io.StringIO()) as out:
            status = gate.check(args)
        return (
            status,
            out.getvalue(),
            json.loads((self.repo.root / "out/gate.json").read_text())[
                "failures"
            ],
        )

    def test_cross_module_rename_preserves_patch_and_changed_lines_are_gated(
        self,
    ):
        source = self.repo.source(
            "Pins.kt", ["fun pinned() = 1", "fun other() = 2"]
        )
        base = self.repo.commit()
        moved = (
            self.repo.root
            / "android/core/connections/src/main/kotlin"
            / PACKAGE
            / source.name
        )
        moved.parent.mkdir(parents=True)
        source.rename(moved)
        self.repo.commit()
        self.floors.write_text(json.dumps(floors(critical={})))
        files = {(PACKAGE, "Pins.kt"): ([line(2, 1), line(3, 1)], (2, 0), None)}
        status, _, failures = self.check(base, files)
        self.assertEqual((0, []), (status, failures))
        roots = gate.source_roots("kotlin", self.repo.root)
        self.assertEqual(
            {},
            gate.changed_lines(
                base,
                roots,
                root=self.repo.root,
                diff_roots=[gate.KOTLIN, *roots],
            ),
        )
        moved.write_text(moved.read_text() + "fun uncovered() = 3\n")
        files[(PACKAGE, "Pins.kt")] = (
            [line(2, 1), line(3, 1), line(4, 0, mi=1)],
            (2, 1),
            None,
        )
        self.floors.write_text(
            json.dumps(floors(total={"line": 50, "branch": 0}, critical={}))
        )
        status, text, failures = self.check(base, files)
        self.assertEqual(
            (1, ["patch coverage 0.0% is under 90%"]), (status, failures)
        )
        self.assertIn(str(moved.relative_to(self.repo.root)) + ":4", text)

    def test_promoting_a_test_source_to_production_counts_new_lines(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        owned = self.repo.root / HOSTS / "New.kt"
        test = (
            self.repo.root
            / "android/app/src/test/kotlin"
            / PACKAGE
            / owned.name
        )
        test.parent.mkdir(parents=True)
        test.write_text(
            f"package {PACKAGE.replace('/', '.')}\nfun promoted() = 2\n"
        )
        base = self.repo.commit()
        test.rename(owned)
        self.repo.commit()
        self.floors.write_text(
            json.dumps(floors(total={"line": 50, "branch": 0}, critical={}))
        )
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None),
            (PACKAGE, owned.name): ([line(2, 0, mi=1)], (0, 1), None),
        }
        status, text, failures = self.check(base, files)
        self.assertEqual(
            (1, ["patch coverage 0.0% is under 90%"]), (status, failures)
        )
        self.assertIn(f"{HOSTS}/New.kt:2", text)

    def test_critical_package_floor_includes_files_moved_between_modules(self):
        self.repo.source("Pins.kt", ["fun pinned() = 1"])
        base = self.repo.commit()
        other = (
            self.repo.root
            / "android/core/data/src/main/kotlin"
            / PACKAGE
            / "HostStore.kt"
        )
        other.parent.mkdir(parents=True)
        other.write_text(
            f"package {PACKAGE.replace('/', '.')}\nfun store() = 2\n"
        )
        self.floors.write_text(
            json.dumps(
                floors(
                    total={"line": 0, "branch": 0},
                    critical={HOSTS: {"line": 80, "branch": 0}},
                )
            )
        )
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None),
            (PACKAGE, other.name): ([line(2, 0, mi=1)], (0, 1), None),
        }
        status, _, failures = self.check(base, files)
        self.assertEqual(1, status)
        self.assertIn(
            "App com/tntmux/feature/hosts lines 50.00% (1/2) is under its floor, 80%",
            failures,
        )

    def test_explicit_critical_sources_keep_the_same_cohort_after_a_package_rename(
        self,
    ):
        moved_package = "com/tntmux/core/connections"
        moved_dir = f"android/core/connections/src/main/kotlin/{moved_package}"
        original = self.repo.source(
            "Pins.kt", ["fun pinned() = 1", "// " + "same content " * 20]
        )
        self.repo.source("Editor.kt", ["fun editor() = 2"])
        self.repo.source("Unrelated.kt", ["fun unrelated() = 3"])
        config = floors(
            total={"line": 0, "branch": 0},
            critical={HOSTS: {"line": 75, "branch": 50}},
        )
        (self.repo.root / "scripts/ci").mkdir(parents=True)
        committed = self.repo.root / "scripts/ci/coverage-floors.json"
        committed.write_text(json.dumps(config))
        base = self.repo.commit()
        moved = self.repo.root / moved_dir / original.name
        moved.parent.mkdir(parents=True)
        original.rename(moved)
        moved.write_text(
            moved.read_text().replace(
                "package com.tntmux.feature.hosts",
                "package com.tntmux.core.connections",
            )
        )
        self.repo.commit()
        # Overlapping paths do not double-count Pins.kt. Another file in the old
        # hosts package is outside this cohort, despite being in the report.
        selectors = {
            HOSTS: [
                f"{HOSTS}/Editor.kt",
                moved_dir,
                moved.relative_to(self.repo.root).as_posix(),
            ]
        }
        config["kotlin"]["critical_sources"] = selectors
        committed.write_text(json.dumps(config))
        files = {
            (moved_package, "Pins.kt"): ([line(2, 0, mi=1)], (0, 1), (0, 2)),
            (PACKAGE, "Editor.kt"): ([line(2, 1)], (1, 0), (1, 0)),
            (PACKAGE, "Unrelated.kt"): ([line(2, 1)], (200, 0), (200, 0)),
        }
        with patch.object(gate, "FLOORS", "scripts/ci/coverage-floors.json"):
            status, text, failures = self.check(base, files)
            self.assertEqual(1, status)
            self.assertIn("no changed executable lines", text)
            self.assertIn(
                f"App {PACKAGE} lines 50.00% (1/2) is under its floor, 75%",
                failures,
            )
            self.assertIn(
                f"App {PACKAGE} branches 33.33% (1/3) is under its floor, 50%",
                failures,
            )
            self.assertIn(
                f"kotlin {PACKAGE} critical sources removed: {HOSTS}/Unrelated.kt",
                text,
            )
            args = type("Args", (), {"kotlin": self.report})
            with contextlib.redirect_stdout(io.StringIO()) as out:
                gate.propose(args)
            proposed = json.loads(out.getvalue())["kotlin"]
            self.assertEqual(selectors, proposed["critical_sources"])
            self.assertEqual(
                {HOSTS: {"line": 49.0, "branch": 32.3}}, proposed["critical"]
            )
            config["kotlin"]["critical"][HOSTS]["line"] = 74.9
            committed.write_text(json.dumps(config))
            self.assertIn(
                f"kotlin {PACKAGE} line 75% to 74.9%",
                self.check(base, files)[1],
            )

    def test_a_critical_label_rename_carries_over_its_selectors_and_floors(
        self,
    ):
        selectors = [f"{HOSTS}/Pins.kt", f"{HOSTS}/Editor.kt"]
        config = floors()
        config["kotlin"]["critical_sources"] = {HOSTS: selectors}
        self.floors.write_text(json.dumps(config))
        base = self.repo.commit()

        bumped_label = floors(critical={"hosts": {"line": 50, "branch": 50}})
        bumped_label["kotlin"]["critical_sources"] = {"hosts": selectors[::-1]}
        with patch.object(gate, "FLOORS", "floors.json"):
            self.assertEqual([], gate.lowered(bumped_label, base))

            bumped_label["kotlin"]["critical"]["hosts"]["branch"] = 49.9
            self.assertEqual(
                [f"kotlin {PACKAGE} branch 50% to 49.9%"],
                gate.lowered(bumped_label, base),
            )

            bumped_label["kotlin"]["critical_sources"]["hosts"].pop()
            self.assertEqual(
                [
                    f"kotlin {PACKAGE} line floor removed",
                    f"kotlin {PACKAGE} branch floor removed",
                ],
                gate.lowered(bumped_label, base),
            )

    def test_a_retained_critical_group_reports_each_source_it_stops_covering(
        self,
    ):
        editor = f"{HOSTS}/Editor.kt"
        token = "android/core/secrets/src/main/kotlin/com/tntmux/core/secrets/TokenStore.kt"
        for source in (editor, token):
            path = self.repo.root / source
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("class Example\n")
        config = floors(critical={"hosts": {"line": 50, "branch": 50}})
        config["kotlin"]["critical_sources"] = {"hosts": [editor, token]}
        self.floors.write_text(json.dumps(config))
        base = self.repo.commit()

        with patch.object(gate, "FLOORS", "floors.json"):
            # A different selector that still covers TokenStore.kt preserves the old membership.
            config["kotlin"]["critical_sources"]["hosts"] = [
                editor,
                token.rsplit("/", 1)[0],
            ]
            self.assertEqual([], gate.lowered(config, base, self.repo.root))

            config["kotlin"]["critical_sources"]["hosts"] = [editor]
            self.assertEqual(
                [f"kotlin hosts critical sources removed: {token}"],
                gate.lowered(config, base, self.repo.root),
            )

    def test_a_critical_source_rename_preserves_membership_only_when_its_new_path_is_covered(
        self,
    ):
        editor = self.repo.source("Editor.kt", ["class Editor"])
        token = self.repo.source("TokenStore.kt", ["class TokenStore"])
        selectors = [
            path.relative_to(self.repo.root).as_posix()
            for path in (editor, token)
        ]
        config = floors(critical={"hosts": {"line": 50, "branch": 50}})
        config["kotlin"]["critical_sources"] = {"hosts": selectors}
        self.floors.write_text(json.dumps(config))
        base = self.repo.commit()

        renamed = token.with_name("SavedTokenStore.kt")
        token.rename(renamed)
        self.repo.commit()
        renamed_path = renamed.relative_to(self.repo.root).as_posix()
        self.assertEqual(
            f"R100\t{selectors[1]}\t{renamed_path}",
            self.repo.git("diff", "--name-status", "--find-renames", base),
        )
        with patch.object(gate, "FLOORS", "floors.json"):
            config["kotlin"]["critical_sources"]["hosts"] = [
                selectors[0],
                renamed_path,
            ]
            self.assertEqual([], gate.lowered(config, base, self.repo.root))

            config["kotlin"]["critical_sources"]["hosts"] = [selectors[0]]
            self.assertEqual(
                [f"kotlin hosts critical sources removed: {renamed_path}"],
                gate.lowered(config, base, self.repo.root),
            )

            renamed.unlink()
            self.assertEqual([], gate.lowered(config, base, self.repo.root))

    def test_a_rename_out_of_an_unchanged_directory_selector_needs_approval(
        self,
    ):
        self.repo.source("Editor.kt", ["class Editor"])
        token = self.repo.source("TokenStore.kt", ["class TokenStore"])
        config = floors(critical={"hosts": {"line": 50, "branch": 50}})
        config["kotlin"]["critical_sources"] = {"hosts": [HOSTS]}
        self.floors.write_text(json.dumps(config))
        base = self.repo.commit()

        destination = (
            f"android/core/secrets/src/main/kotlin/{PACKAGE}/SavedTokenStore.kt"
        )
        path = self.repo.root / destination
        path.parent.mkdir(parents=True)
        token.rename(path)
        self.repo.commit()
        with patch.object(gate, "FLOORS", "floors.json"):
            self.assertEqual(
                [f"kotlin hosts critical sources removed: {destination}"],
                gate.lowered(config, base, self.repo.root),
            )

    def test_first_explicit_selectors_keep_the_legacy_prefix_members(self):
        for name in ("Editor.kt", "TokenStore.kt"):
            self.repo.source(name, ["class Example"])
        config = floors()
        base = self.repo.commit()
        with patch.object(gate, "FLOORS", "floors.json"):
            config["kotlin"]["critical_sources"] = {HOSTS: [HOSTS]}
            self.assertEqual([], gate.lowered(config, base, self.repo.root))
            config["kotlin"]["critical_sources"][HOSTS] = [f"{HOSTS}/Editor.kt"]
            self.assertEqual(
                [
                    f"kotlin {PACKAGE} critical sources removed: {HOSTS}/TokenStore.kt"
                ],
                gate.lowered(config, base, self.repo.root),
            )

    def test_explicit_critical_selectors_require_measurements_for_each_source(
        self,
    ):
        self.repo.source("Pins.kt", ["fun pinned() = 1"])
        directory = f"android/core/connections/src/main/kotlin/{PACKAGE}"
        present = self.repo.root / directory / "Present.kt"
        present.parent.mkdir(parents=True)
        present.write_text(
            "package com.tntmux.feature.hosts\nfun present() = 2\n"
        )
        present.with_name("Missing.kt").write_text(
            "package com.tntmux.feature.hosts\nfun missing() = 3\n"
        )
        base = self.repo.commit()
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None),
            (PACKAGE, "Present.kt"): ([line(2, 1)], (1, 0), None),
        }
        config = floors()
        for selector, message in (
            (directory, "sources missing from the kotlin report"),
            (f"{directory}/Missing.kt", "matches no measured kotlin source"),
            (
                f"{directory}/Nonexistent.kt",
                "matches no measured kotlin source",
            ),
        ):
            with self.subTest(selector=selector):
                config["kotlin"]["critical_sources"] = {
                    HOSTS: [f"{HOSTS}/Pins.kt", selector]
                }
                self.floors.write_text(json.dumps(config))
                with self.assertRaisesRegex(ValueError, message):
                    self.check(base, files)
                with self.assertRaisesRegex(ValueError, message):
                    gate.propose(type("Args", (), {"kotlin": self.report}))

    def test_explicit_critical_selector_schema_is_fail_closed(self):
        for selectors in (
            None,
            [],
            {},
            {"unknown": [HOSTS]},
            {HOSTS: []},
            {HOSTS: HOSTS},
            {HOSTS: [None]},
            {HOSTS: [""]},
            {HOSTS: [HOSTS, HOSTS]},
            {HOSTS: [HOSTS + "/../other"]},
            {HOSTS: ["/" + HOSTS]},
            {HOSTS: ["android/app/src/test/kotlin/com/tntmux/feature/hosts"]},
            {
                HOSTS: [
                    "android/core/testing/src/main/kotlin/com/tntmux/core/testing"
                ]
            },
        ):
            with self.subTest(selectors=selectors):
                config = floors()
                config["kotlin"]["critical_sources"] = selectors
                self.floors.write_text(json.dumps(config))
                with self.assertRaisesRegex(
                    ValueError, "critical_sources|source selector"
                ):
                    gate.load_floors()
        config = dict(floors(), rust=dict(rust_floors(), critical_sources={}))
        self.floors.write_text(json.dumps(config))
        with self.assertRaises(ValueError):
            gate.load_floors()

    def test_aggregate_report_requires_unambiguous_sources_in_each_module(self):
        self.repo.source("Pins.kt", ["fun pinned() = 1"])
        other = (
            self.repo.root
            / "android/feature/hosts/src/main/kotlin"
            / PACKAGE
            / "Other.kt"
        )
        other.parent.mkdir(parents=True)
        other.write_text(
            f"package {PACKAGE.replace('/', '.')}\nfun other() = 2\n"
        )
        self.report.write_text(
            jacoco({(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)})
        )
        with self.assertRaisesRegex(
            ValueError, "none of android/feature/hosts"
        ):
            gate.kotlin(self.report, self.repo.root)
        other.rename(other.with_name("Pins.kt"))
        with self.assertRaisesRegex(ValueError, "ambiguous JaCoCo source"):
            gate.kotlin(self.report, self.repo.root)

    def test_codecov_counts_a_partly_taken_branch_as_a_miss_and_a_line_that_ran_as_a_hit(
        self,
    ):
        self.assertTrue(
            gate.kotlin_hit(covered_instructions=3, missed_branches=0)
        )
        # Some instructions missed but no branch: the line ran.
        self.assertTrue(
            gate.kotlin_hit(covered_instructions=1, missed_branches=0)
        )
        self.assertFalse(
            gate.kotlin_hit(covered_instructions=5, missed_branches=1)
        )
        self.assertFalse(
            gate.kotlin_hit(covered_instructions=0, missed_branches=0)
        )

    def test_the_patch_counts_only_changed_executable_lines(self):
        self.repo.source("Pins.kt", ["fun a() = 1", "fun b() = 2"])
        base = self.repo.commit()
        # Lines 2-3 unchanged; 4 and 5 new: one partly covered branch, one comment (no code in the report).
        self.repo.source(
            "Pins.kt",
            [
                "fun a() = 1",
                "fun b() = 2",
                "fun c(x: Int) = if (x > 0) 1 else 2",
                "// note",
            ],
        )
        self.repo.commit()
        files = {
            (PACKAGE, "Pins.kt"): (
                [line(2, 3), line(3, 0, mi=3), line(4, 4, cb=1, mb=1)],
                (2, 1),
                (1, 1),
            )
        }
        status, text, failures = self.check(base, files)
        self.assertEqual(1, status)
        self.assertIn("0 of 1 changed executable lines covered", text)
        self.assertIn(f"`{HOSTS}/Pins.kt:4`", text)
        self.assertEqual(["patch coverage 0.0% is under 90%"], failures)
        # Every branch taken: the change passes.
        files[(PACKAGE, "Pins.kt")] = (
            [line(2, 3), line(3, 0, mi=3), line(4, 4, cb=2)],
            (2, 1),
            (2, 0),
        )
        status, text, failures = self.check(base, files)
        self.assertEqual((0, []), (status, failures))
        self.assertIn("1 of 1 changed executable lines covered, 100.0%", text)

    def test_a_rename_or_deletion_is_no_new_code_and_untracked_files_count_whole_locally(
        self,
    ):
        self.repo.source("Old.kt", ["fun a() = 1", "fun b() = 2"])
        self.repo.source("Gone.kt", ["fun c() = 3"])
        base = self.repo.commit()
        self.repo.git("mv", f"{HOSTS}/Old.kt", f"{HOSTS}/New.kt")
        (self.repo.root / HOSTS / "Gone.kt").unlink()
        self.repo.commit()
        self.assertEqual(
            {}, gate.changed_lines(base, [gate.KOTLIN], root=self.repo.root)
        )
        self.repo.source("Draft.kt", ["fun d() = 4"])
        self.assertEqual(
            {f"{HOSTS}/Draft.kt": {1, 2}},
            gate.changed_lines(
                base, [gate.KOTLIN], worktree=True, root=self.repo.root
            ),
        )
        # A fresh history's diff starts from the empty tree: every line is new.
        self.assertEqual(
            {f"{HOSTS}/New.kt": {1, 2, 3}},
            gate.changed_lines(
                "4b825dc642cb6eb9a060e54bf8d69288fbee4904",
                [gate.KOTLIN],
                root=self.repo.root,
            ),
        )

    def test_a_change_with_no_executable_lines_passes_the_patch(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.repo.source("Pins.kt", ["fun a() = 1", "// only a comment"])
        self.repo.commit()
        status, text, failures = self.check(
            base, {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
        )
        self.assertEqual((0, []), (status, failures))
        self.assertIn("no changed executable lines", text)

    def test_the_total_and_each_critical_module_answer_to_their_floors(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        self.repo.source(
            "Keys.kt", ["fun b() = 1"], package="com/tntmux/feature/keys"
        )
        base = self.repo.commit()
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (60, 40), (50, 50)),
            ("com/tntmux/feature/keys", "Keys.kt"): (
                [line(2, 1)],
                (100, 0),
                (10, 0),
            ),
        }
        self.floors.write_text(
            json.dumps(floors(total={"line": 80, "branch": 54.5}))
        )
        self.assertEqual(0, self.check(base, files)[0])
        # Exactly at a floor passes (60/100 against 60); a tenth under fails.
        self.floors.write_text(
            json.dumps(
                floors(
                    total={"line": 80, "branch": 54.6},
                    critical={HOSTS: {"line": 60, "branch": 50.1}},
                )
            )
        )
        status, _, failures = self.check(base, files)
        self.assertEqual(1, status)
        # Rounded down: 60/110 is over 54.54% and under 54.55%, and must not print as 54.55%.
        self.assertEqual(
            [
                "App Total branches 54.54% (60/110) is under its floor, 54.6%",
                f"App {PACKAGE} branches 50.00% (50/100) is under its floor, 50.1%",
            ],
            failures,
        )

    def test_a_critical_module_that_matches_nothing_fails_closed(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.floors.write_text(
            json.dumps(
                floors(
                    critical={
                        f"{gate.KOTLIN}/com/tntmux/moved": {
                            "line": 1,
                            "branch": 1,
                        }
                    }
                )
            )
        )
        with self.assertRaisesRegex(
            ValueError, "matches no measured kotlin source"
        ):
            self.check(
                base, {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
            )

    def test_a_change_without_its_report_fails_closed(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.repo.source("Pins.kt", ["fun a() = 2"])
        self.repo.commit()
        args = type("Args", (), {"kotlin": None, "since": base, "out": None})
        with self.assertRaisesRegex(ValueError, "no kotlin report"):
            gate.check(args)

    def test_inlined_library_sources_are_listed_not_counted_and_packages_match_their_directories(
        self,
    ):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None),
            (PACKAGE, "_Collections.kt"): (
                [line(900, 0, mi=4)],
                (0, 9),
                (0, 4),
            ),
        }
        self.report.write_text(jacoco(files))
        report = gate.kotlin(self.report, self.repo.root)
        self.assertEqual([f"{HOSTS}/_Collections.kt"], report.strays)
        self.assertEqual({"line": [1, 1], "branch": [0, 0]}, gate.total(report))
        self.assertIn(
            "Not counted: 1 sources the report lists outside the measured sources: library code Kotlin "
            "inlined into our classes, and the modules coverage-exclusions.json leaves out.",
            self.check(base, files)[1],
        )
        self.repo.source(
            "Elsewhere.kt", ["fun b() = 1"], package="com/tntmux/feature/keys"
        ).write_text("package com.tntmux\n")
        with self.assertRaisesRegex(
            ValueError, "package must match its directory"
        ):
            self.check(base, files)

    def configure(self, key, value):
        self.repo.git("config", key, value)
        self.addCleanup(self.repo.git, "config", "--unset", key)

    def test_the_diffs_form_is_fixed_whatever_the_users_git_settings(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        # Changed lines 3 and 11, nine apart, with unchanged ones between.
        self.repo.source(
            "Pins.kt",
            [
                "fun a() = 1",
                "fun b() = 2",
                *(f"// {n}" for n in range(7)),
                "fun c() = 3",
            ],
        )
        self.repo.commit()
        expected = {f"{HOSTS}/Pins.kt": {3, 4, 5, 6, 7, 8, 9, 10, 11}}
        self.assertEqual(
            expected,
            gate.changed_lines(base, [gate.KOTLIN], root=self.repo.root),
        )
        self.repo.source(
            "Pins.kt",
            [
                "fun a() = 1",
                "fun b() = 2",
                *(f"// {n}" for n in range(7)),
                "fun c() = 4",
            ],
        )
        self.repo.commit()
        head = self.repo.git("rev-parse", "HEAD~1")
        # Hunks stay apart whatever widens or merges them.
        self.configure("diff.interHunkContext", "10")
        self.repo.source(
            "Pins.kt",
            [
                "fun a() = 1",
                "fun b() = 9",
                *(f"// {n}" for n in range(7)),
                "fun c() = 5",
            ],
        )
        with patch.dict("os.environ", {"GIT_DIFF_OPTS": "--unified=5"}):
            self.assertEqual(
                {f"{HOSTS}/Pins.kt": {3, 11}},
                gate.changed_lines(
                    head, [gate.KOTLIN], worktree=True, root=self.repo.root
                ),
            )
        # Prefixes: noprefix between commits, mnemonic ones (c/ and w/) against the working tree.
        self.configure("diff.noprefix", "true")
        self.assertEqual(
            {f"{HOSTS}/Pins.kt": {11}},
            gate.changed_lines(head, [gate.KOTLIN], root=self.repo.root),
        )
        self.repo.git("config", "diff.noprefix", "false")
        self.configure("diff.mnemonicPrefix", "true")
        self.assertEqual(
            {f"{HOSTS}/Pins.kt": {3, 11}},
            gate.changed_lines(
                head, [gate.KOTLIN], worktree=True, root=self.repo.root
            ),
        )

    def test_every_changed_file_is_read_whatever_its_name_or_content(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.configure("core.quotePath", "true")
        # Git ends a name with a space with a tab, and quotes non-ASCII ones unless told not to.
        for name in ("My Pins.kt", "Café.kt"):
            self.repo.source(name, ["fun b() = 2"])
        # A file git would call binary: by attribute, or for a NUL byte.
        (self.repo.root / ".gitattributes").write_text("Marked.kt -diff\n")
        self.repo.source("Marked.kt", ["fun c() = 3"])
        (self.repo.root / HOSTS / "Nul.kt").write_text(
            f'package {PACKAGE.replace("/", ".")}\nval d = "\0"\n'
        )
        self.repo.commit()
        self.assertEqual(
            {
                f"{HOSTS}/{name}": {1, 2}
                for name in ("My Pins.kt", "Café.kt", "Marked.kt", "Nul.kt")
            },
            gate.changed_lines(base, [gate.KOTLIN], root=self.repo.root),
        )
        # The same names untracked, in a local run.
        for name in ("Other Pins.kt", "Naïve.kt"):
            self.repo.source(name, ["fun e() = 5"])
        found = gate.changed_lines(
            base, [gate.KOTLIN], worktree=True, root=self.repo.root
        )
        self.assertEqual({1, 2}, found[f"{HOSTS}/Other Pins.kt"])
        self.assertEqual({1, 2}, found[f"{HOSTS}/Naïve.kt"])

    def test_an_added_line_that_reads_like_a_header_is_content(self):
        self.repo.source(
            "Pins.kt", ["fun a() = 1", "fun b() = 2", "fun c() = 3"]
        )
        base = self.repo.commit()
        # "+++ b/elsewhere" in the diff, with a later hunk of the same file after it.
        self.repo.source(
            "Pins.kt",
            ["fun a() = 1", "++ b/elsewhere", "fun b() = 2", "fun c() = 4"],
        )
        self.repo.commit()
        self.assertEqual(
            {f"{HOSTS}/Pins.kt": {3, 5}},
            gate.changed_lines(base, [gate.KOTLIN], root=self.repo.root),
        )

    def test_a_source_outside_the_measured_packages_fails_closed(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        for package in ("", "org/elsewhere"):
            with self.subTest(package=package):
                path = self.repo.root / gate.KOTLIN / package / "Stray.kt"
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(
                    (
                        f"package {package.replace('/', '.')}\n"
                        if package
                        else ""
                    )
                    + "fun c() = 3\n"
                )
                self.assertEqual(
                    [str(path.relative_to(self.repo.root))],
                    gate.misplaced_packages(self.repo.root),
                )
                path.unlink()
        # The root package's report key has no empty segment.
        self.report.write_text(
            jacoco({("", "Root.kt"): ([line(1, 1)], (1, 0), None)})
        )
        (self.repo.root / gate.KOTLIN / "Root.kt").write_text("fun d() = 4\n")
        self.assertIn(
            f"{gate.KOTLIN}/Root.kt",
            gate.kotlin(self.report, self.repo.root).lines,
        )

    def test_a_local_run_counts_its_uncommitted_edits(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.repo.source("Pins.kt", ["fun a() = 1", "fun b() = 2"])
        status, text, _ = self.check(
            base,
            {
                (PACKAGE, "Pins.kt"): (
                    [line(2, 1), line(3, 0, mi=2)],
                    (1, 1),
                    None,
                )
            },
        )
        self.assertEqual(1, status)
        self.assertIn(f"`{HOSTS}/Pins.kt:3`", text)
        # A new file alone, even where git status is told to hide untracked files.
        self.repo.source("Pins.kt", ["fun a() = 1"])
        self.repo.source("Draft.kt", ["fun c() = 3"])
        self.configure("status.showUntrackedFiles", "no")
        files = {
            (PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None),
            (PACKAGE, "Draft.kt"): ([line(2, 0, mi=2)], (0, 1), None),
        }
        status, text, _ = self.check(base, files)
        self.assertEqual(1, status)
        self.assertIn(f"`{HOSTS}/Draft.kt:2`", text)

    def test_a_check_that_stops_early_leaves_no_earlier_summary(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        out = self.repo.root / "out"
        out.mkdir()
        (out / "gate.md").write_text(
            "## Coverage\nthe report's summary, without the patch\n"
        )
        (out / "gate.json").write_text('{"failures": []}\n')
        self.floors.write_text("{}")
        args = type(
            "Args", (), {"kotlin": self.report, "since": base, "out": out}
        )
        with self.assertRaisesRegex(ValueError, "unknown schema"):
            gate.check(args)
        self.assertEqual([], list(out.iterdir()))

    def test_app_sources_outside_the_gates_roots_fail_closed(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        for path in (
            "android/app/src/main/java/com/tntmux/Old.java",
            "android/app/src/coverage/kotlin/com/tntmux/A.kt",
            "android/app/src/debug/kotlin/com/tntmux/B.kt",
        ):
            with self.subTest(path=path):
                (self.repo.root / path).parent.mkdir(
                    parents=True, exist_ok=True
                )
                (self.repo.root / path).write_text("package com.tntmux\n")
                self.assertEqual([path], gate.unread_sources(self.repo.root))
                (self.repo.root / path).unlink()
        # Test sources are the tests, not the app.
        (self.repo.root / "android/app/build.gradle.kts").write_text(
            'plugins { id("tntmux.android-application") }\n'
        )
        for path in (
            "android/app/src/test/kotlin/com/tntmux/PinsTest.kt",
            "android/app/src/androidTest/kotlin/com/tntmux/PinsDeviceTest.kt",
            "android/app/src/debugTestFixtures/kotlin/com/tntmux/Fixture.kt",
            "android/core/testing/src/main/kotlin/SharedCase.kt",
        ):
            (self.repo.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.repo.root / path).write_text(
                "package com.tntmux\n@org.junit.Test fun case() = Unit\n"
            )
        self.assertEqual([], gate.unread_sources(self.repo.root))

    def test_floors_cover_every_report_and_a_lowered_floor_is_reported(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        (self.repo.root / "scripts/ci").mkdir(parents=True)
        committed = self.repo.root / "scripts/ci/coverage-floors.json"
        committed.write_text(json.dumps(floors()))
        base = self.repo.commit()
        files = {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
        lower = floors(
            patch_percent=80, total={"line": 40, "branch": 50}, critical={}
        )
        self.floors.write_text(json.dumps(lower))
        with patch.object(gate, "FLOORS", "scripts/ci/coverage-floors.json"):
            committed.write_text(json.dumps(lower))
            status, text, _ = self.check(base, files)
        self.assertEqual(0, status)
        self.assertIn(
            "**Floors lowered (each needs a maintainer's approval):** patch 90% to 80%; kotlin total line "
            "50% to 40%; kotlin com/tntmux/feature/hosts line floor removed; "
            "kotlin com/tntmux/feature/hosts branch floor removed",
            text,
        )
        without = floors()
        del without["kotlin"]
        self.floors.write_text(json.dumps(without))
        with self.assertRaisesRegex(ValueError, "no floors for kotlin"):
            self.check(base, files)

    def test_sources_missing_from_the_report_are_listed(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        self.repo.source("Shape.kt", ["interface Shape"])
        base = self.repo.commit()
        text = self.check(
            base, {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
        )[1]
        self.assertIn(
            f"Not in the report (no code, or not measured): `{HOSTS}/Shape.kt`.",
            text,
        )
        # A changed one is called out apart from the rest.
        self.repo.source("Shape.kt", ["interface Shape", "interface Edge"])
        self.repo.commit()
        text = self.check(
            base, {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
        )[1]
        self.assertIn(
            f"**Changed, but not in the report** (no code, or not measured): `{HOSTS}/Shape.kt`.",
            text,
        )
        self.assertNotIn("Not in the report", text)

    def test_a_percentage_just_under_the_gate_never_prints_as_the_gate(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        base = self.repo.commit()
        self.repo.source(
            "Pins.kt",
            ["fun a() = 1", *(f"fun f{n}() = {n}" for n in range(10000))],
        )
        self.repo.commit()
        # 8,999 of 10,000 is 89.99%, which rounding would print as 90.0%.
        lines = [line(n, 1) for n in range(3, 9002)] + [
            line(n, 0, mi=1) for n in range(9002, 10003)
        ]
        status, text, failures = self.check(
            base, {(PACKAGE, "Pins.kt"): (lines, (8999, 1001), None)}
        )
        self.assertEqual(
            (1, ["patch coverage 89.9% is under 90%"]), (status, failures[:1])
        )
        self.assertIn(
            "8999 of 10000 changed executable lines covered, 89.9% (at least 90%).",
            text,
        )

    def test_floors_are_percentages_to_one_decimal_with_every_metric(self):
        for broken in (
            dict(floors(), patch=0),
            dict(floors(), schema_version=1),
            dict(floors(), go={}),
            dict(floors(), rust={}),
            dict(
                floors(),
                rust={"total": {"line": 50, "branch": 50}, "critical": {}},
            ),
            dict(
                floors(),
                rust_harness={
                    "total": {"line": 50, "branch": 50},
                    "critical": {},
                },
            ),
            floors(total={"line": 100, "branch": 1}),
            floors(total={"line": 98.75, "branch": 1}),
            floors(total={"line": 98}),
            floors(critical={HOSTS: {"line": 1}}),
        ):
            with self.subTest(broken=broken):
                self.floors.write_text(json.dumps(broken))
                with self.assertRaises(ValueError):
                    gate.load_floors()

    def crate_source(self, name, lines):
        (self.repo.root / FFI).parent.mkdir(parents=True, exist_ok=True)
        (self.repo.root / FFI).write_text("fn ffi() {}\n")
        (self.repo.root / VT).parent.mkdir(parents=True, exist_ok=True)
        (self.repo.root / VT).write_text("fn vt() {}\n")
        path = self.repo.root / CORE / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("".join(f"{text}\n" for text in lines))
        return f"{CORE}/{name}"

    def test_a_rust_line_counts_when_it_ran_and_only_measured_lines_count(self):
        keys = self.crate_source("keys.rs", ["fn a() {}", "fn b() {}"])
        tests = self.crate_source("keys_tests.rs", ["fn t() {}"])
        self.floors.write_text(json.dumps(dict(floors(), rust=rust_floors())))
        base = self.repo.commit()
        self.crate_source(
            "keys.rs",
            [
                "fn a() {}",
                "fn b() {}",
                "fn c() {}",
                "fn d() {}",
                "#[cfg(test)]",
                "mod tests { fn u() {} }",
            ],
        )
        self.crate_source("keys_tests.rs", ["fn t() {}", "fn v() {}"])
        self.repo.commit()
        # Lines 3 and 4 are new code (one ran); 5-6 are a test module, which the report leaves out
        # (rust_coverage.test_ranges), as it leaves out a *_tests.rs file.
        crates = rust_report({keys: ([1, 3], [2, 4], (3, 4))})
        status, text, failures = self.check(base, None, crates)
        self.assertEqual(
            (1, ["patch coverage 50.0% is under 90%"]), (status, failures)
        )
        self.assertIn("1 of 2 changed executable lines covered", text)
        self.assertIn(f"- `{keys}:4`: `fn d() {{}}`", text)
        self.assertIn("| Crates | Lines | Floor | Regions | Floor |", text)
        self.assertIn(
            "| `keys.rs` | 50.00% (2/4) | 50% | 75.00% (3/4) | 50% |", text
        )
        self.assertNotIn(tests, text)
        crates = rust_report({keys: ([1, 2, 3, 4], [], (4, 4))})
        self.assertEqual((0, []), self.check(base, None, crates)[::2])

    def test_changed_async_trait_bodies_are_listed_as_unseen_not_counted(self):
        transport = self.crate_source(
            "transport/openssh.rs",
            [
                "fn a() {}",
                "#[async_trait]",
                "impl T for C {",
                "    async fn exec(&self) {",
                "        run(1);",
                "    }",
                "}",
            ],
        )
        self.floors.write_text(
            json.dumps(dict(floors(), rust=rust_floors(critical={})))
        )
        base = self.repo.commit()
        self.crate_source(
            "transport/openssh.rs",
            [
                "fn a() {}",
                "#[async_trait]",
                "impl T for C {",
                "    async fn exec(&self) {",
                "        run(2);",
                "        // why",
                "    }",
                "}",
                "#[cfg(test)]",
                "mod tests {",
                "    #[async_trait]",
                "    impl T for Fake {",
                "        async fn exec(&self) { run(3); }",
                "    }",
                "}",
            ],
        )
        self.repo.commit()
        # rustc maps the signature line, not the body.
        status, text, failures = self.check(
            base, None, rust_report({transport: ([1, 4], [], (2, 2))})
        )
        self.assertEqual((0, []), (status, failures))
        self.assertIn("**Patch:** no changed executable lines.", text)
        # The comment and the test module's fake aren't listed.
        self.assertIn(f"`{transport}`: 5.", text)

    def test_the_crates_answer_to_their_floors_by_file_and_directory(self):
        keys = self.crate_source("keys.rs", ["fn a() {}"])
        frame = self.crate_source("control/frame.rs", ["fn b() {}"])
        model = self.crate_source("control/model/replies.rs", ["fn c() {}"])
        critical = {
            f"{CORE}/keys.rs": {"line": 99, "region": 50},
            f"{CORE}/control": {"line": 75, "region": 50},
        }
        self.floors.write_text(
            json.dumps(dict(floors(), rust=rust_floors(critical=critical)))
        )
        base = self.repo.commit()
        crates = rust_report(
            {
                keys: ([1, 2], [], (2, 2)),
                frame: ([1, 2], [3], (1, 2)),
                model: ([1, 2, 3], [], (3, 3)),
            }
        )
        self.assertEqual((0, []), self.check(base, None, crates)[::2])
        crates["files"][model]["hit"], crates["files"][model]["missed"] = (
            [1],
            [2, 3],
        )
        crates["files"][model]["lines"] = [1, 3]
        status, _, failures = self.check(base, None, crates)
        # control: 3 of 6 lines, under its 75%.
        self.assertEqual(
            (1, ["Crates control lines 50.00% (3/6) is under its floor, 75%"]),
            (status, failures),
        )

    def test_a_rust_module_split_keeps_each_lanes_floors(self):
        source = self.crate_source("client.rs", ["pub fn open() {}"])
        directory = f"{CORE}/client"
        config = floors()
        for lane, minimum in (("rust", 91), ("rust_harness", 89)):
            config[lane] = rust_floors(
                critical={source: {"line": minimum, "region": 88}}
            )
        self.floors.write_text(json.dumps(config))
        base = self.repo.commit()
        (self.repo.root / source).unlink()
        self.crate_source("client/mod.rs", ["mod actor;"])
        self.crate_source("client/actor.rs", ["pub fn open() {}"])
        for lane in ("rust", "rust_harness"):
            critical = config[lane]["critical"]
            critical[directory] = critical.pop(source)
        with patch.object(gate, "FLOORS", "floors.json"):
            self.assertEqual([], gate.lowered(config, base))

            config["rust"]["critical"][directory]["line"] = 90
            del config["rust_harness"]["critical"][directory]
            self.assertEqual(
                [
                    "rust client.rs line 91% to 90%",
                    "rust_harness client.rs line floor removed",
                    "rust_harness client.rs region floor removed",
                ],
                gate.lowered(config, base),
            )

    def test_each_crates_report_meets_its_own_floors(self):
        keys = self.crate_source("keys.rs", ["fn a() {}"])
        self.floors.write_text(json.dumps(dict(floors(), rust=rust_floors())))
        base = self.repo.commit()
        # A crate the report doesn't measure at all.
        crates = rust_report({keys: ([1], [], (1, 1))})
        del crates["files"][FFI]
        with self.assertRaisesRegex(
            ValueError, "none of crates/tntmux-ffi/src's source files"
        ):
            self.check(base, None, crates)
        # The harness without the JVM proof, or the reverse, meets neither set; nor does an older report.
        for crates in (
            rust_report({keys: ([1], [], (1, 1))}, harness=True, jvm=False),
            rust_report({keys: ([1], [], (1, 1))}, jvm=True),
            dict(rust_report({keys: ([1], [], (1, 1))}), schema_version=1),
        ):
            with self.subTest(
                crates={
                    k: crates[k] for k in ("schema_version", "harness", "jvm")
                }
            ):
                with self.assertRaises(ValueError):
                    self.check(base, None, crates)
        plain = rust_report({keys: ([1], [], (1, 1))})
        self.assertEqual((0, []), self.check(base, None, plain)[::2])
        with self.assertRaisesRegex(
            ValueError, "two reports for the same floors: rust"
        ):
            self.check(base, None, [plain, plain])
        # Every test's report needs the harness's floors.
        with self.assertRaisesRegex(ValueError, "no floors for rust_harness"):
            self.check(
                base,
                None,
                [plain, rust_report({keys: ([1], [], (1, 1))}, harness=True)],
            )
        # A changed crate source with only the app's report fails closed.
        self.crate_source("keys.rs", ["fn a() {}", "fn b() {}"])
        self.repo.commit()
        self.repo.source("Pins.kt", ["fun a() = 1"])
        with self.assertRaisesRegex(
            ValueError, "rust source lines but no rust report"
        ):
            self.check(
                base, {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
            )

    def test_with_every_tests_report_the_patch_counts_it_and_both_floor_sets_hold(
        self,
    ):
        keys = self.crate_source("keys.rs", ["fn a() {}"])
        transport = self.crate_source("transport/ssh.rs", ["fn a() {}"])
        harness_floors = rust_floors(
            critical={f"{CORE}/transport": {"line": 90, "region": 50}}
        )
        self.floors.write_text(
            json.dumps(
                dict(
                    floors(),
                    rust=rust_floors(critical={}),
                    rust_harness=harness_floors,
                )
            )
        )
        base = self.repo.commit()
        self.crate_source(
            "transport/ssh.rs", ["fn a() {}", "fn b() {", "    connect();", "}"]
        )
        # Only the harness reaches the transport's new line.
        plain = rust_report(
            {keys: ([1], [], (1, 1)), transport: ([1], [3], (1, 2))}
        )
        full = rust_report(
            {keys: ([1], [], (1, 1)), transport: ([1, 3], [], (2, 2))},
            harness=True,
        )
        status, text, failures = self.check(base, None, [plain, full])
        self.assertEqual((0, []), (status, failures))
        self.assertIn("1 of 1 changed executable lines covered", text)
        self.assertIn("| Crates | Lines | Floor | Regions | Floor |", text)
        self.assertIn(
            "| Crates, with the harness | Lines | Floor | Regions | Floor |",
            text,
        )
        # Without it, the plain report counts the line as missed.
        status, text, failures = self.check(base, None, plain)
        self.assertEqual(
            (1, ["patch coverage 0.0% is under 90%"]), (status, failures)
        )
        # The harness's floors hold every test's report.
        full["files"][transport].update(hit=[1], missed=[3], lines=[1, 2])
        status, _, failures = self.check(base, None, [plain, full])
        self.assertIn(
            "Crates, with the harness transport lines 50.00% (1/2) is under its floor, 90%",
            failures,
        )

    def test_schema_1s_crates_floors_are_compared_as_the_harnesss(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        (self.repo.root / "scripts/ci").mkdir(parents=True)
        committed = self.repo.root / "scripts/ci/coverage-floors.json"
        committed.write_text(
            json.dumps(
                dict(
                    floors(),
                    schema_version=1,
                    rust=rust_floors(total={"line": 90, "region": 89}),
                )
            )
        )
        base = self.repo.commit()
        files = {(PACKAGE, "Pins.kt"): ([line(2, 1)], (1, 0), None)}
        # Plain floors under the old ones lower nothing: the old ones become the harness's.
        new = dict(
            floors(),
            rust=rust_floors(total={"line": 80, "region": 79}),
            rust_harness=rust_floors(total={"line": 90, "region": 89}),
        )
        self.floors.write_text(json.dumps(new))
        with patch.object(gate, "FLOORS", "scripts/ci/coverage-floors.json"):
            committed.write_text(json.dumps(new))
            self.assertNotIn("Floors lowered", self.check(base, files)[1])
            lowered = dict(
                new, rust_harness=rust_floors(total={"line": 89, "region": 89})
            )
            committed.write_text(json.dumps(lowered))
            self.floors.write_text(json.dumps(lowered))
            self.assertIn(
                "rust_harness total line 90% to 89%", self.check(base, files)[1]
            )

    def test_a_crate_the_gate_doesnt_measure_fails_closed(self):
        self.crate_source("keys.rs", ["fn a() {}"])
        for path in (
            "crates/tntmux-harness/src/lib.rs",
            "crates/tntmux-testkit/src/lib.rs",
            "crates/tntmux-ffi/src/lib.rs",
            "crates/tntmux-core/tests/x.rs",
        ):
            (self.repo.root / path).parent.mkdir(parents=True, exist_ok=True)
            (self.repo.root / path).write_text("fn a() {}\n")
        self.assertEqual([], gate.unread_sources(self.repo.root))
        (self.repo.root / "crates/tntmux-new/src").mkdir(parents=True)
        (self.repo.root / "crates/tntmux-new/src/lib.rs").write_text(
            "fn a() {}\n"
        )
        self.assertEqual(
            ["crates/tntmux-new/src/lib.rs"],
            gate.unread_sources(self.repo.root),
        )

    def test_propose_sets_each_floor_a_point_under_its_measurement(self):
        self.repo.source("Pins.kt", ["fun a() = 1"])
        self.report.write_text(
            jacoco({(PACKAGE, "Pins.kt"): ([line(2, 1)], (9999, 1), (995, 5))})
        )
        args = type("Args", (), {"kotlin": self.report})
        with contextlib.redirect_stdout(io.StringIO()) as out:
            gate.propose(args)
        proposed = json.loads(out.getvalue())
        # 99.99% and 99.5% round down to 99.9 and 99.5, less a point, never over 99.
        self.assertEqual(
            {"line": 98.9, "branch": 98.5}, proposed["kotlin"]["total"]
        )
        self.assertEqual(
            {"line": 98.9, "branch": 98.5},
            proposed["kotlin"]["critical"][HOSTS],
        )
        self.floors.write_text(json.dumps(proposed))
        self.assertEqual(proposed, gate.load_floors())

    def test_the_repository_production_sources_are_measured(self):
        self.assertEqual([], gate.unread_sources(COMMITTED.parents[2]))

    def test_the_committed_floors_name_existing_modules(self):
        committed = gate.load_floors(COMMITTED)
        self.assertEqual(90, committed["patch"])
        root = COMMITTED.parents[2]
        kotlin = committed["kotlin"]
        for module in kotlin["critical"]:
            explicit = kotlin.get("critical_sources")
            if explicit is None:
                self.assertTrue((root / module).is_dir(), module)
                continue
            for source in explicit[module]:
                path = root / source
                files = [path] if path.is_file() else path.rglob("*.kt")
                self.assertTrue(
                    any(
                        file.is_file() and file.suffix == ".kt"
                        for file in files
                    ),
                    source,
                )
        # The crates' critical modules are directories or files under the measured roots.
        for module in [
            *committed["rust"]["critical"],
            *committed["rust_harness"]["critical"],
        ]:
            self.assertTrue((root / module).exists(), module)
            self.assertTrue(
                any(module.startswith(source + "/") for source in gate.RUST),
                module,
            )


if __name__ == "__main__":
    unittest.main()
