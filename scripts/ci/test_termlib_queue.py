"""Offline termlib queue workflows and the real series at its pinned gitlink."""

import contextlib
import importlib.util
import io
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

import patch_series
import termlib_sources

import termlib_queue as queue

KT = "lib/src/main/java/org/Café layout.kt"
C = "lib/src/main/cpp/term.c"


def run(repo, *args):
    return subprocess.run(
        ["git", "-C", str(repo), *queue.IDENTITY, *args],
        check=True,
        text=True,
        capture_output=True,
    ).stdout.strip()


def write(repo, path, text):
    (repo / path).parent.mkdir(parents=True, exist_ok=True)
    (repo / path).write_text(text)


def commit(repo, message):
    run(repo, "add", "-A")
    run(repo, "commit", "-q", "-m", message)
    return run(repo, "rev-parse", "HEAD")


def message(subject):
    return (
        subject
        + "\n\nDescription: Exercise the queue.\nOrigin: vendor\nForwarded: no\n"
        "Applied-Upstream: no\nLast-Update: 2026-11-24"
    )


LINES = "".join(f"line {n}\n" for n in range(1, 21))


class TermlibQueueTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.upstream = self.tmp / "termlib"
        self.upstream.mkdir()
        run(self.upstream, "init", "-q")
        write(self.upstream, KT, LINES)
        write(self.upstream, C, LINES)
        self.pin = commit(self.upstream, "0.1")
        run(self.upstream, "branch", "-M", "release")
        self.patches = self.tmp / "patches"
        self.patches.mkdir()
        (self.patches / "kotlin-excludes").write_text("org/Excluded.kt\n")
        self.make_queue()
        # A local clone stands in for the submodule.
        self.submodule = self.tmp / "submodule"
        subprocess.run(
            ["git", "clone", "-q", str(self.upstream), str(self.submodule)],
            check=True,
        )
        run(self.submodule, "checkout", "-q", "--detach", self.pin)
        self.scratch = self.tmp / "scratch"

    def tearDown(self):
        shutil.rmtree(self.tmp)

    def make_queue(self, extra_hunk=False):
        run(self.upstream, "checkout", "-q", "--detach", self.pin)
        text = LINES.replace("line 3\n", "line 3 ours // TNTmux: first edit.\n")
        if extra_hunk:
            text = text.replace(
                "line 12\n", "line 12 ours // TNTmux: a separate edit.\n"
            )
        write(self.upstream, KT, text)
        commit(self.upstream, message("Ours"))
        write(
            self.upstream,
            KT,
            text.replace("line 17\n", "line 17 later // TNTmux: later edit.\n"),
        )
        commit(self.upstream, message("Later"))
        write(
            self.upstream,
            C,
            LINES.replace(
                "line 10\n", "line 10 native // TNTmux: native edit.\n"
            ),
        )
        commit(self.upstream, message("Native fix"))
        patch_series.export(self.upstream, self.pin, self.patches)
        run(self.upstream, "checkout", "-q", "release")

    def upstream_release(self, kt=None, c=None):
        if kt is not None:
            write(self.upstream, KT, kt)
        if c is not None:
            write(self.upstream, C, c)
        target = commit(self.upstream, "0.2")
        run(self.submodule, "fetch", "-q", "origin")
        return target

    def quiet(self, call, *args, **kwargs):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            result = call(*args, **kwargs)
        return result, out.getvalue()

    def snapshot(self):
        return {path.name: path.read_text() for path in self.patches.iterdir()}

    def test_apply_then_export_round_trips_the_patches_byte_for_byte(self):
        before = self.snapshot()
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        subjects = run(
            self.scratch, "log", "--reverse", "--format=%s", "queue-base..HEAD"
        ).splitlines()
        self.assertEqual(["Ours", "Later", "Native fix"], subjects)
        self.quiet(
            queue.export, self.scratch, False, self.submodule, self.patches
        )
        self.assertEqual(before, self.snapshot())

    def test_import_keeps_upstream_bytes_with_a_contributors_crlf_setting(self):
        config = self.tmp / "gitconfig"
        config.write_text("[core]\n    autocrlf = true\n")
        with mock.patch.dict(os.environ, GIT_CONFIG_GLOBAL=str(config)):
            self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
            self.assertNotIn(b"\r\n", (self.scratch / KT).read_bytes())
            self.quiet(
                queue.export,
                self.scratch,
                False,
                self.submodule,
                self.patches,
                check=True,
            )

    def test_an_ordinary_commit_uses_the_queue_identity(self):
        for key, value in (
            ("user.name", "Contributor"),
            ("user.email", "contributor@example.com"),
        ):
            run(self.submodule, "config", key, value)
        config = self.tmp / "gitconfig"
        config.write_text(
            "[author]\n    name = Author\n    email = author@example.com\n"
            "[committer]\n    name = Committer\n    email = committer@example.com\n"
        )
        with mock.patch.dict(os.environ, GIT_CONFIG_GLOBAL=str(config)):
            self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
            with (self.scratch / KT).open("a") as source:
                source.write("// TNTmux: another edit.\n")
            subprocess.run(
                [
                    "git",
                    "-C",
                    self.scratch,
                    "commit",
                    "-qasm",
                    message("Another edit"),
                ],
                check=True,
                timeout=10,
            )
            self.quiet(
                queue.export, self.scratch, False, self.submodule, self.patches
            )
            identity = "TNTmux patch queue <patches@tntmux.invalid>"
            self.assertEqual(
                f"{identity}\n{identity}",
                run(
                    self.scratch, "show", "-s", "--format=%an <%ae>%n%cn <%ce>"
                ),
            )
            mail = patch_series.read(self.patches)[-1].read_text()
            self.assertIn(f"From: {identity}\n", mail)
            self.assertNotIn("@example.com", mail)
            self.assertNotIn("Signed-off-by:", mail)

    def test_an_unrelated_upstream_change_rebases_cleanly_and_pin_moves_the_submodule(
        self,
    ):
        target = self.upstream_release(
            kt=LINES.replace("line 10\n", "line 10 upstream\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        counts, _ = self.quiet(
            queue.rebase, self.scratch, target, False, self.submodule
        )
        self.assertEqual({}, counts)
        self.quiet(
            queue.export, self.scratch, True, self.submodule, self.patches
        )
        self.assertEqual(target, run(self.submodule, "rev-parse", "HEAD"))
        # The exported patches apply to the new pin, as the build applies them.
        patch_series.apply(self.submodule, self.patches)
        self.assertIn("line 10 native", (self.submodule / C).read_text())
        self.assertIn("line 10 upstream", (self.submodule / KT).read_text())

    def test_measure_counts_each_patchs_conflicting_regions_and_carries_on_with_upstreams_side(
        self,
    ):
        target = self.upstream_release(
            kt=LINES.replace("line 3\n", "line 3 upstream\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        counts, out = self.quiet(
            queue.rebase, self.scratch, target, True, self.submodule
        )
        self.assertEqual({"Ours": 1}, counts)
        self.assertIn("Ours: 1 conflicting region", out)
        # Upstream's side won, so that patch is gone; the others survive.
        subjects = run(
            self.scratch, "log", "--reverse", "--format=%s", f"{target}..HEAD"
        ).splitlines()
        self.assertEqual(["Later", "Native fix"], subjects)
        # A measured result drops patches' changes, so it is never exported, and the patch files stay as they were.
        before = self.snapshot()
        with self.assertRaisesRegex(SystemExit, "rebased with --measure"):
            queue.export(self.scratch, True, self.submodule, self.patches)
        self.assertEqual(before, self.snapshot())
        self.assertEqual(self.pin, run(self.submodule, "rev-parse", "HEAD"))

    def test_measure_resolves_by_region_so_a_patchs_clean_hunks_survive(self):
        self.make_queue(extra_hunk=True)
        target = self.upstream_release(
            kt=LINES.replace("line 3\n", "line 3 upstream\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        counts, _ = self.quiet(
            queue.rebase, self.scratch, target, True, self.submodule
        )
        self.assertEqual({"Ours": 1}, counts)
        kt = (self.scratch / KT).read_text()
        self.assertIn("line 3 upstream\n", kt)
        self.assertIn("line 12 ours // TNTmux:", kt)
        self.assertIn("line 17 later // TNTmux:", kt)

    def test_measure_counts_a_file_upstream_deleted_and_carries_on(self):
        run(self.upstream, "rm", "-q", C)
        target = commit(self.upstream, "0.2")
        run(self.submodule, "fetch", "-q", "origin")
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        counts, _ = self.quiet(
            queue.rebase, self.scratch, target, True, self.submodule
        )
        self.assertEqual({"Native fix": 1}, counts)
        self.assertFalse((self.scratch / C).exists())

    def test_export_refuses_a_change_its_patch_cant_carry_and_leaves_the_files(
        self,
    ):
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        # Even a root-relative patch can't carry one of the files the build excludes.
        path = termlib_sources.KOTLIN + "/org/Excluded.kt"
        write(self.scratch, path, "// TNTmux: excluded edit.\n")
        run(self.scratch, "add", "-A")
        run(self.scratch, "commit", "-q", "--amend", "--no-edit")
        before = self.snapshot()
        with self.assertRaisesRegex(
            ValueError, "term.*patches may change only sources included"
        ):
            queue.export(self.scratch, False, self.submodule, self.patches)
        self.assertEqual(before, self.snapshot())

    def test_export_refuses_two_commits_for_one_patch(self):
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        write(self.scratch, C, LINES.replace("line 11\n", "line 11 more\n"))
        run(self.scratch, "add", "-A")
        run(self.scratch, "commit", "-q", "-m", message("Native fix"))
        with self.assertRaisesRegex(ValueError, "distinct descriptive subject"):
            queue.export(self.scratch, False, self.submodule, self.patches)

    def test_without_measure_a_conflict_stops_for_the_user_and_export_follows_the_resolution(
        self,
    ):
        target = self.upstream_release(
            c=LINES.replace("line 10\n", "line 10 upstream\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        with self.assertRaisesRegex(SystemExit, "conflict in Native fix"):
            self.quiet(
                queue.rebase, self.scratch, target, False, self.submodule
            )
        with self.assertRaisesRegex(SystemExit, "a rebase is still under way"):
            queue.export(self.scratch, False, self.submodule, self.patches)
        # Resolved by hand, as the docstring says: both changes kept, then `git rebase --continue` (the clone's own
        # identity commits it).
        write(
            self.scratch,
            C,
            LINES.replace(
                "line 10\n",
                "line 10 upstream native // TNTmux: keep both edits.\n",
            ),
        )
        subprocess.run(["git", "-C", str(self.scratch), "add", C], check=True)
        subprocess.run(
            [
                "git",
                "-C",
                str(self.scratch),
                "-c",
                "core.editor=true",
                "rebase",
                "--continue",
            ],
            check=True,
            capture_output=True,
        )
        self.quiet(
            queue.export, self.scratch, True, self.submodule, self.patches
        )
        self.assertEqual(target, run(self.submodule, "rev-parse", "HEAD"))
        self.assertIn(
            "+line 10 upstream native",
            (self.patches / "0003-native-fix.patch").read_text(),
        )
        subprocess.run(
            [
                "git",
                "-C",
                str(self.submodule),
                "apply",
                "--check",
                str(self.patches / "0003-native-fix.patch"),
            ],
            check=True,
        )

    def test_inspecting_the_base_cannot_replace_the_queue_or_advance_its_pin(
        self,
    ):
        target = self.upstream_release(c=LINES + "upstream\n")
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        run(self.scratch, "checkout", "-q", "--detach", "queue-base")
        before = self.snapshot()
        with self.assertRaisesRegex(
            SystemExit, "switch to patch-queue/termlib"
        ):
            queue.export(self.scratch, True, self.submodule, self.patches)
        with self.assertRaisesRegex(
            SystemExit, "switch to patch-queue/termlib"
        ):
            queue.rebase(self.scratch, target, False, self.submodule)
        self.assertEqual(self.pin, run(self.scratch, "rev-parse", "queue-base"))
        self.assertEqual(before, self.snapshot())

    def test_a_patch_upstream_made_itself_is_dropped_and_export_says_so(self):
        target = self.upstream_release(
            kt=LINES.replace("line 3\n", "line 3 ours // TNTmux: first edit.\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        counts, _ = self.quiet(
            queue.rebase, self.scratch, target, False, self.submodule
        )
        self.assertEqual({}, counts)
        _, out = self.quiet(
            queue.export, self.scratch, False, self.submodule, self.patches
        )
        self.assertEqual(
            ["dropped 0001-ours.patch"],
            [line for line in out.splitlines() if line.startswith("dropped")],
        )
        self.assertEqual(
            ["0001-later.patch", "0002-native-fix.patch"],
            [p.name for p in patch_series.read(self.patches)],
        )

    def test_the_target_must_be_a_full_commit_id_already_fetched(self):
        target = self.upstream_release(
            kt=LINES.replace("line 20\n", "line 20 upstream\n")
        )
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        run(self.upstream, "tag", "v0.2", target)
        for bad in ("v0.2", target[:12], "main"):
            with self.assertRaisesRegex(
                SystemExit, "full 40-character commit id"
            ):
                queue.rebase(self.scratch, bad, False, self.submodule)
        with self.assertRaisesRegex(SystemExit, "fetch it there first"):
            queue.rebase(self.scratch, "0" * 40, False, self.submodule)
        # An annotated tag's own id names the release too, but isn't the commit the gitlink records.
        run(self.upstream, "tag", "-a", "-m", "0.2", "r0.2", target)
        run(self.submodule, "fetch", "-q", "--tags", "origin")
        tag_object = run(self.submodule, "rev-parse", "r0.2")
        self.assertNotEqual(target, tag_object)
        with self.assertRaisesRegex(SystemExit, "a tag object's id won't do"):
            queue.rebase(self.scratch, tag_object, False, self.submodule)

    def test_a_series_naming_a_missing_patch_fails(self):
        (self.patches / "series").write_text(
            "0001-ours.patch\n0002-gone.patch\n"
        )
        with self.assertRaisesRegex(ValueError, "missing or unsafe patch"):
            queue.apply(self.scratch, self.submodule, self.patches)

    def test_preparation_preserves_outputs_on_failure_and_restores_removed_patch(
        self,
    ):
        source = self.submodule / termlib_sources.NATIVE
        script = source / "upstream-test.sh"
        script.write_text("#!/bin/sh\n")
        script.chmod(0o755)
        out = self.tmp / "build"

        def prepare():
            termlib_sources.prepare("native", source, self.patches, out)

        prepare()
        result = out / "term.c"
        patched, timestamp = result.read_bytes(), result.stat().st_mtime_ns
        prepare()
        self.assertEqual(timestamp, result.stat().st_mtime_ns)
        self.assertTrue((out / script.name).stat().st_mode & 0o111)
        script.chmod(0o644)
        prepare()
        self.assertFalse((out / script.name).stat().st_mode & 0o111)
        native = self.patches / "0003-native-fix.patch"
        native.write_text(
            native.read_text().replace("-line 10\n", "-no longer upstream\n")
        )
        with self.assertRaisesRegex(ValueError, "git am"):
            prepare()
        self.assertEqual(
            (patched, timestamp),
            (result.read_bytes(), result.stat().st_mtime_ns),
        )
        native.unlink()
        order = self.patches / "series"
        order.write_text(order.read_text().replace(native.name + "\n", ""))
        prepare()
        self.assertEqual((source / "term.c").read_bytes(), result.read_bytes())
        self.assertGreater(result.stat().st_mtime_ns, timestamp)

    def test_build_projects_both_parts_of_one_root_relative_patch(self):
        self.quiet(queue.apply, self.scratch, self.submodule, self.patches)
        extra = self.scratch / termlib_sources.KOTLIN / "org/Café.kt"
        extra.write_text(
            "// TNTmux: a Kotlin source with a non-ASCII filename.\n"
        )
        for path in (C, KT):
            file = self.scratch / path
            file.write_text(file.read_text() + "// TNTmux: shared edit.\n")
        commit(self.scratch, message("Edit both source trees"))
        self.quiet(
            queue.export, self.scratch, False, self.submodule, self.patches
        )
        for kind, path in (("kotlin", KT), ("native", C)):
            root = termlib_sources.ROOTS[kind]
            out = self.tmp / kind
            termlib_sources.prepare(
                kind, self.submodule / root, self.patches, out
            )
            self.assertEqual(
                (self.scratch / path).read_bytes(),
                (out / Path(path).relative_to(root)).read_bytes(),
            )
            if kind == "kotlin":
                self.assertEqual(
                    extra.read_bytes(), (out / "org/Café.kt").read_bytes()
                )


class PinnedTermlibTest(unittest.TestCase):
    def test_the_pinned_series_imports_and_exports_byte_for_byte(self):
        with tempfile.TemporaryDirectory() as work:
            repo = Path(work) / "queue"
            queue.apply(repo)
            queue.export(repo, False, check=True)

    def test_trace_build_instruments_real_sources_and_restores_them_if_gradle_fails(
        self,
    ):
        spec = importlib.util.spec_from_file_location(
            "gboard_trace", queue.ROOT / "scripts/android/gboard-trace.py"
        )
        trace = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(trace)
        with tempfile.TemporaryDirectory() as work:
            root = Path(work)
            patches = root / "patches"
            shutil.copytree(queue.PATCHES, patches)
            copies = {
                key: root / getattr(trace, key).name
                for key in ("ENGINE", "DESKTOP", "KEYBOARD")
            }
            for key, path in copies.items():
                shutil.copyfile(getattr(trace, key), path)

            def snapshot():
                return {
                    path: path.read_bytes()
                    for path in [*patches.iterdir(), *copies.values()]
                }

            before = snapshot()

            def check_trace(tests):
                self.assertTrue(tests)
                in_use = snapshot()
                with self.assertRaisesRegex(
                    SystemExit, "already using this checkout"
                ):
                    trace.build(tests=True)
                self.assertEqual(in_use, snapshot())
                out = root / "generated"
                termlib_sources.prepare(
                    "kotlin",
                    queue.SUBMODULE / termlib_sources.KOTLIN,
                    patches,
                    out,
                )
                ime = (
                    out / Path(trace.IME).relative_to(termlib_sources.KOTLIN)
                ).read_text()
                self.assertIn(
                    "return tracedConnection(createForTrace(outAttrs), outAttrs)",
                    ime,
                )
                for key, marker in (
                    ("ENGINE", '.put("sent"'),
                    ("DESKTOP", '.put("screen"'),
                    ("KEYBOARD", '.put("text"'),
                    ("KEYBOARD", '.put("pasted"'),
                ):
                    self.assertIn(marker, copies[key].read_text())
                raise RuntimeError("Gradle failed")

            with mock.patch.multiple(
                trace, PATCHES=patches, assemble_trace=check_trace, **copies
            ):
                with self.assertRaisesRegex(RuntimeError, "Gradle failed"):
                    trace.build(tests=True)
            self.assertEqual(before, snapshot())


if __name__ == "__main__":
    unittest.main()
