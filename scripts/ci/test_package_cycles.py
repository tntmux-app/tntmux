"""Source graph and fail-closed ratchet fixtures; no Android build required."""

import json
import os
import sys
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import package_cycles as p


class GraphTest(unittest.TestCase):
    def test_symbols_imports_aliases_members_stars_and_qualified_references(
        self,
    ):
        edges = p.graph(
            {
                "A.kt": "package a\nclass Outer { object Inner }\nfun String.extension() = this\nval value = 1\ntypealias Alias = Outer\n",
                "B.kt": "package b\nimport a.Outer.Inner as Renamed\nimport a.extension\nimport a.*\nfun use() = a.value\n",
                "C.kt": "package c\nimport a.Alias\nimport generated.R\nimport bindings.Generated\nclass C\n",
            }
        )
        self.assertEqual(set(edges), {("b", "a"), ("c", "a")})
        self.assertTrue(any("B.kt:2:" in w for w in edges["b", "a"]))

    def test_android_generated_classes_belong_to_their_source_packages(self):
        for namespace, caller, reference in (
            (
                "com.tntmux",
                "com.tntmux.notify",
                "val icon = com.tntmux.R.drawable.icon",
            ),
            (
                "org.connectbot.terminal",
                "com.tntmux.terminal.a11y",
                "import org.connectbot.terminal.R.string.label",
            ),
            (
                "org.connectbot.terminal",
                "com.tntmux.terminal.a11y",
                "val debug = org.connectbot.terminal.BuildConfig.DEBUG",
            ),
        ):
            with self.subTest(reference=reference):
                edges = p.graph(
                    {
                        "Owner.kt": f"package {namespace}\nimport {caller}.Caller\nclass Owner",
                        "Caller.kt": f"package {caller}\n{reference}\nclass Caller",
                    }
                )
                self.assertEqual(
                    p.cyclic_edges(edges),
                    {(namespace, caller), (caller, namespace)},
                )

    def test_unscanned_namespaces_do_not_resolve_to_their_parent_package(self):
        edges = p.graph(
            {
                "App.kt": "package com.tntmux\nclass App",
                "Ui.kt": "package elsewhere\nimport com.tntmux.ffi.R\nimport com.tntmux.ffi.GeneratedBinding",
            }
        )
        self.assertEqual(edges, {})

    def test_formatted_imports_and_backticked_qualified_names_close_cycles(
        self,
    ):
        for use in (
            "import terminal.gl/* comment */.*",
            "import terminal.gl .*",
            "import unknown.Library; import terminal.gl.*",
            "val atlas = `terminal`.gl.Atlas()",
        ):
            with self.subTest(use=use):
                edges = p.graph(
                    {
                        "Atlas.kt": "package terminal.gl\nimport ui.Ui\nclass Atlas",
                        "Ui.kt": "package ui\n" + use + "\nclass Ui",
                    }
                )
                self.assertEqual(
                    p.cyclic_edges(edges),
                    {("terminal.gl", "ui"), ("ui", "terminal.gl")},
                )

    def test_generic_receiver_destructuring_and_backtick_declarations_close_cycles(
        self,
    ):
        for declaration, symbol in [
            ("fun <T : Any> make() = Unit", "make"),
            ("val <T : Any> T.foo: Int get() = 1", "foo"),
            ("fun @receiver:Ann(1) String.annotated() = Unit", "annotated"),
            ("fun (() -> Unit).wrapped() = Unit", "wrapped"),
            ("val (left, right) = Pair(1, 2)", "right"),
            ("fun `don't miss`() = Unit", "`don't miss`"),
        ]:
            with self.subTest(declaration=declaration):
                edges = p.graph(
                    {
                        "A.kt": "package a\nimport b.B\n" + declaration,
                        "B.kt": "package b\nimport a." + symbol + "\nclass B",
                    }
                )
                self.assertEqual(
                    p.cyclic_edges(edges), {("a", "b"), ("b", "a")}
                )

    def test_constructor_properties_are_not_package_symbols(self):
        edges = p.graph(
            {
                "Services.kt": "package com.x\nimport com.x.ui.Screen\nclass Services(val terminal: Int, var core: Int)",
                "Screen.kt": "package com.x.ui\nimport com.x.terminal.api.External\nimport com.x.core.Binding\nclass Screen",
            }
        )
        self.assertEqual(set(edges), {("com.x", "com.x.ui")})
        self.assertEqual(p.cyclic_edges(edges), set())

    def test_delegated_properties_close_the_same_cycle_with_or_without_a_type(
        self,
    ):
        for annotation in ("", ": State"):
            with self.subTest(annotation=annotation):
                edges = p.graph(
                    {
                        "Api.kt": "package terminal.api\nimport terminal.state.State\n"
                        "val subscription"
                        + annotation
                        + " by lazy { State() }",
                        "State.kt": "package terminal.state\nimport terminal.api.subscription\n"
                        "class State { fun current() = subscription }",
                    }
                )
                self.assertEqual(
                    p.cyclic_edges(edges),
                    {
                        ("terminal.api", "terminal.state"),
                        ("terminal.state", "terminal.api"),
                    },
                )

    def test_property_names_precede_delegates_accessors_and_following_declarations(
        self,
    ):
        for declaration in (
            "val subscription by lazy { B() }",
            "val subscription get() = B()",
            "val subscription = B()\nval later = 1",
            "val <T> List<T>?.subscription by lazy { B() }",
            "val (() -> Unit).subscription get() = B()",
            "val @receiver:Ann(1) String.\nsubscription get() = B()",
            "val `subscription` by lazy { B() }",
        ):
            with self.subTest(declaration=declaration):
                edges = p.graph(
                    {
                        "A.kt": "package a\nimport b.B\n" + declaration,
                        "B.kt": "package b\nimport a.subscription\nclass B",
                    }
                )
                self.assertEqual(
                    p.cyclic_edges(edges), {("a", "b"), ("b", "a")}
                )

    def test_raw_string_closing_quote_runs_keep_following_code(self):
        for closing in ['"""', '""""', '"""""', '""""""']:
            with self.subTest(closing=closing):
                edges = p.graph(
                    {
                        "A.kt": "package a\nclass A",
                        "B.kt": 'package b\nval raw = """a.A'
                        + closing
                        + "\nfun use() = a.A()",
                    }
                )
                self.assertEqual(set(edges), {("b", "a")})
                self.assertEqual(len(edges["b", "a"]), 1)
                self.assertIn("B.kt:3:", next(iter(edges["b", "a"])))

    def test_unicode_declarations_and_qualified_references_close_cycles(self):
        edges = p.graph(
            {
                "A.kt": "package a\nimport b.B\nfun café() = Unit",
                "B.kt": "package b\nclass B { fun use() = a.café() }",
            }
        )
        self.assertEqual(p.cyclic_edges(edges), {("a", "b"), ("b", "a")})

    def test_comments_literals_and_templates(self):
        edges = p.graph(
            {
                "A.kt": "package a\nclass A\n",
                "B.kt": '''package b
// import a.A
/* /* a.A */ import a.A */
val x = "a.A"
val raw = """a.A"""
val c = 'x'
val template = "${a.A()}"
''',
            }
        )
        self.assertEqual(set(edges), {("b", "a")})
        self.assertEqual(len(edges["b", "a"]), 1)
        self.assertIn("B.kt:7:", next(iter(edges["b", "a"])))
        with self.assertRaises(ValueError):
            p.code("/* never closes")

    def test_cycles_exclude_outgoing_and_self_edges(self):
        edges = {("a", "b"): (), ("b", "c"): (), ("c", "a"): (), ("c", "d"): ()}
        self.assertEqual(
            p.cyclic_edges(edges), {("a", "b"), ("b", "c"), ("c", "a")}
        )
        self.assertEqual(p.cyclic_edges({("a", "b"): ()}), set())


class RatchetTest(unittest.TestCase):
    def repo(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        self.root = root
        self.write("A.kt", "package a\nimport b.B\nclass A\n")
        self.write("B.kt", "package b\nimport a.A\nclass B\n")
        self.commit()
        self.allow([], p.TERMLIB_ALLOWANCE)
        return root

    def write(self, name, text, directory=p.SOURCES):
        path = self.root / directory / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def allow(self, edges, file=p.ALLOWANCE):
        path = self.root / file
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"cyclic_edges": edges}), encoding="utf-8")

    def commit(self):
        subprocess.run(["git", "add", "."], cwd=self.root, check=True)
        subprocess.run(
            [
                "git",
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.com",
                "commit",
                "-qm",
                "fixture",
            ],
            cwd=self.root,
            check=True,
        )

    def upstream(self, files, patches=None):
        repository = self.root / p.TERMLIB
        repository.mkdir(parents=True)
        subprocess.run(["git", "init", "-q", str(repository)], check=True)
        for path, text in files.items():
            self.write(path, text, p.TERMLIB + "/" + p.UPSTREAM_KOTLIN)
        subprocess.run(["git", "add", "."], cwd=repository, check=True)
        subprocess.run(
            [
                "git",
                "-c",
                "user.name=Fixture",
                "-c",
                "user.email=fixture@example.com",
                "commit",
                "-qm",
                "pinned upstream",
            ],
            cwd=repository,
            check=True,
        )
        pin = p.git(repository, "rev-parse", "HEAD").strip()
        subprocess.run(
            [
                "git",
                "update-index",
                "--add",
                "--cacheinfo",
                f"160000,{pin},{p.TERMLIB}",
            ],
            cwd=self.root,
            check=True,
        )
        self.write(
            "build.gradle.kts",
            """
tasks.register<PreparePatchedTermlibSources>("preparePatchedTermlibSources") {
    upstreamDirectory.set(layout.projectDirectory.dir("../../third_party/termlib/lib/src/main/java"))
    patchDirectory.set(layout.projectDirectory.dir("patches"))
}
""",
            "android/termlib",
        )
        self.write("kotlin-excludes", "Excluded.kt\n", p.TERMLIB_PATCHES)
        self.write(
            "series",
            "".join(name + "\n" for name in patches or {}),
            p.TERMLIB_PATCHES,
        )
        for name, patch in (patches or {}).items():
            root_path = "lib/src/main/java/Ime.kt"
            mail = (
                f"From {'0' * 40} Mon Sep 17 00:00:00 2001\nFrom: Fixture <fixture@example.com>\n"
                f"Date: Mon, 23 Nov 2026 00:00:00 +0000\nSubject: {name}\n\nDescription: Add the hook.\n"
                "Origin: vendor\nForwarded: no\nApplied-Upstream: no\nLast-Update: 2026-11-23\n---\n"
                f"diff --git a/{root_path} b/{root_path}\n"
                + patch.replace("/Ime.kt", "/" + root_path)
            )
            self.write(name, mail, p.TERMLIB_PATCHES)
        return repository

    def test_bootstrap_is_bounded_by_base_sources_and_missing_inputs_fail(self):
        root = self.repo()
        with self.assertRaises(OSError):
            p.check(root, "HEAD")
        self.allow([["a", "b"], ["b", "a"]])
        self.assertEqual(p.check(root, "HEAD"), (2, 2))
        self.write("C.kt", "package c\nimport a.A\nclass C\n")
        self.write("A.kt", "package a\nimport b.B\nimport c.C\nclass A\n")
        self.allow([["a", "b"], ["b", "a"], ["a", "c"], ["c", "a"]])
        with self.assertRaisesRegex(ValueError, "only shrink"):
            p.check(root, "HEAD")

    def test_shrinking_stale_new_cycle_and_empty_allowance(self):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        self.commit()
        self.write("B.kt", "package b\nclass B\n")
        with self.assertRaisesRegex(ValueError, "stale"):
            p.check(root, "HEAD")
        self.allow([])
        self.assertEqual(p.check(root, "HEAD"), (1, 0))
        self.commit()
        self.write("B.kt", "package b\nimport a.A\nclass B\n")
        with self.assertRaisesRegex(ValueError, "A.kt:2:"):
            p.check(root, "HEAD")
        self.allow([["a", "b"], ["b", "a"]])
        with self.assertRaisesRegex(ValueError, "only shrink"):
            p.check(root, "HEAD")

    def test_inter_module_package_cycle_is_detected(self):
        root = self.repo()
        old = root / p.SOURCES / "B.kt"
        other = root / "android/feature/sessions/src/main/kotlin/B.kt"
        other.parent.mkdir(parents=True)
        old.rename(other)
        self.allow([])
        with self.assertRaisesRegex(
            ValueError, "feature/sessions/src/main/kotlin/B.kt:2"
        ):
            p.check(root, "HEAD")

    def test_owned_fixtures_are_outside_the_production_cycle_graph(self):
        root = self.repo()
        self.upstream({"Upstream.kt": "package upstream\nclass Upstream"})
        self.allow([["a", "b"], ["b", "a"]])
        self.write(
            "A.kt", "package a\nimport b.B\nimport fixture.Fixture\nclass A"
        )
        for module in ("android/core/keyvault", "android/termlib"):
            with self.subTest(module=module):
                directory = f"{module}/src/testFixtures/kotlin"
                self.write(
                    "Fixture.kt",
                    "package fixture\nimport a.A\nclass Fixture",
                    directory,
                )
                build = root / module / "build.gradle.kts"
                original = (
                    build.read_text()
                    if build.exists()
                    else 'plugins { id("tntmux.android-library") }\n'
                )
                build.write_text(original)
                with self.assertRaisesRegex(ValueError, directory):
                    p.check(root, "HEAD")
                if module == "android/termlib":
                    original = (
                        'plugins { id("tntmux.android-library") }\n' + original
                    )
                build.write_text(
                    original + "\nandroid { testFixtures.enable = true }\n"
                )
                self.assertEqual(p.check(root, "HEAD"), (2, 2))
                self.write(
                    "Fixture.kt",
                    'package fixture\n@org.junit.Test fun wouldNeverRun() = error("unrun")',
                    directory,
                )
                with self.assertRaisesRegex(ValueError, directory):
                    p.check(root, "HEAD")
                (root / directory / "Fixture.kt").unlink()

    def test_misplaced_owned_fixtures_fail_closed(self):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        for source in ("testFixtures/java", "debugTestFixtures/kotlin"):
            with self.subTest(source=source):
                directory = f"android/core/keyvault/src/{source}"
                self.write(
                    "Fixture.kt", "package fixture\nclass Fixture", directory
                )
                with self.assertRaisesRegex(ValueError, directory):
                    p.check(root, "HEAD")
                (root / directory / "Fixture.kt").unlink()

    def test_terminal_cycles_are_bound_to_existing_owned_sources(self):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        self.write(
            "Gl.kt",
            "package gl\nimport rendering.Renderer\nclass Gl",
            p.TERMLIB_KOTLIN,
        )
        self.write(
            "Renderer.kt",
            "package rendering\nimport gl.Gl\nclass Renderer",
            p.TERMLIB_KOTLIN,
        )
        (root / p.TERMLIB_ALLOWANCE).unlink()
        self.commit()
        self.allow(
            [["gl", "rendering"], ["rendering", "gl"]], p.TERMLIB_ALLOWANCE
        )
        self.assertEqual(p.check(root, "HEAD"), (4, 4))
        self.write(
            "Gl.kt",
            "package gl\nimport a.A\nimport rendering.Renderer\nclass Gl",
            p.TERMLIB_KOTLIN,
        )
        self.write("A.kt", "package a\nimport b.B\nimport gl.Gl\nclass A")
        with self.assertRaisesRegex(ValueError, "Gl.kt:2:"):
            p.check(root, "HEAD")
        self.allow(
            [
                ["gl", "rendering"],
                ["rendering", "gl"],
                ["a", "gl"],
                ["gl", "a"],
            ],
            p.TERMLIB_ALLOWANCE,
        )
        with self.assertRaisesRegex(ValueError, "only shrink"):
            p.check(root, "HEAD")

    def test_only_owned_terminal_main_sources_enter_graph(self):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        self.write(
            "A.kt", "package a\nimport b.B\nimport excluded.External\nclass A"
        )
        (root / ".gitignore").write_text(
            "/android/termlib/build/\n", encoding="utf-8"
        )
        for directory in (
            "android/termlib/build/generated",
            "android/termlib/src/test/kotlin",
            "android/ffi/src/main/kotlin",
            "third_party/termlib/src/main/kotlin",
        ):
            self.write(
                "External.kt",
                "package excluded\nimport a.A\nclass External",
                directory,
            )
        self.assertEqual(p.check(root, "HEAD"), (2, 2))
        self.write(
            "External.kt", "package excluded", "android/termlib/src/main/java"
        )
        with self.assertRaisesRegex(ValueError, "src/main/java/External.kt"):
            p.check(root, "HEAD")

    def test_pinned_upstream_imports_close_cycles_and_new_ime_package_fails(
        self,
    ):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        self.upstream(
            {
                "ImeInputView.kt": "package org.connectbot.terminal\nimport org.slf4j.LoggerFactory\nclass ImeInputView\n"
            }
        )
        self.write(
            "Api.kt",
            "package api\nimport org.connectbot.terminal.ImeInputView\nclass Api",
            p.TERMLIB_KOTLIN,
        )
        self.write(
            "Selection.kt",
            "package org.connectbot.terminal\nimport api.Api\nclass Selection",
            p.TERMLIB_KOTLIN,
        )
        self.write(
            "LoggerFactory.kt",
            "package org.slf4j\nimport api.Api\nobject LoggerFactory",
            p.TERMLIB_KOTLIN,
        )
        (root / p.TERMLIB_ALLOWANCE).unlink()
        self.commit()
        self.allow(
            [
                ["api", "org.connectbot.terminal"],
                ["org.connectbot.terminal", "api"],
                ["org.connectbot.terminal", "org.slf4j"],
                ["org.slf4j", "api"],
            ],
            p.TERMLIB_ALLOWANCE,
        )
        self.assertEqual(p.check(root, "HEAD"), (6, 6))
        self.commit()
        self.write(
            "Ime.kt",
            "package ime\nimport org.connectbot.terminal.ImeInputView\nclass Ime",
            p.TERMLIB_KOTLIN,
        )
        self.write(
            "Selection.kt",
            "package org.connectbot.terminal\nimport api.Api\nimport ime.Ime\nclass Selection",
            p.TERMLIB_KOTLIN,
        )
        with self.assertRaisesRegex(
            ValueError, "Ime.kt:2: import org.connectbot.terminal.ImeInputView"
        ):
            p.check(root, "HEAD")

    def test_upstream_uses_pin_build_exclusions_and_ordered_patches(self):
        root = self.repo()
        repository = self.upstream(
            {
                "Ime.kt": "package upstream\nclass Original\n",
                "Excluded.kt": "package excluded\nclass Excluded\n",
            },
            {
                "0001-first.patch": "--- a/Ime.kt\n+++ b/Ime.kt\n@@ -1,2 +1,2 @@\n package upstream\n-class Original\n+class Intermediate // TNTmux: first hook.\n",
                "0002-second.patch": "--- a/Ime.kt\n+++ b/Ime.kt\n@@ -1,2 +1,3 @@\n package upstream\n-class Intermediate // TNTmux: first hook.\n+import owned.Api\n+class Patched // TNTmux: final hook.\n",
            },
        )
        (repository / p.UPSTREAM_KOTLIN / "Ime.kt").write_text(
            "package dirty\nclass Dirty\n"
        )
        sources = p.upstream_sources(root)
        self.assertEqual(
            list(sources.values()),
            [
                "package upstream\nimport owned.Api\nclass Patched // TNTmux: final hook.\n"
            ],
        )
        self.assertEqual(
            set(
                p.graph(
                    {
                        **sources,
                        "Api.kt": "package owned\nimport upstream.Patched\nclass Api",
                    }
                )
            ),
            {("upstream", "owned"), ("owned", "upstream")},
        )
        self.commit()
        self.write("0002-second.patch", "not a patch\n", p.TERMLIB_PATCHES)
        self.assertEqual(p.upstream_sources(root, "HEAD"), sources)
        with self.assertRaisesRegex(ValueError, "0002-second.patch: export"):
            p.upstream_sources(root)
        (repository / ".git").rename(repository / ".git-hidden")
        with self.assertRaisesRegex(
            ValueError, "initialize third_party/termlib"
        ):
            p.upstream_sources(root)

    def test_upstream_exclusions_reject_globs_and_unrecognized_copy_rules(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream"})
        for rule in [
            "*.kt",
            "org/*/Terminal.kt",
            "exclude(names)",
            "../Other.kt",
        ]:
            self.write("kotlin-excludes", rule, p.TERMLIB_PATCHES)
            with (
                self.subTest(rule=rule),
                self.assertRaisesRegex(
                    ValueError, "exact relative Kotlin filename"
                ),
            ):
                p.upstream_sources(root)

    def test_upstream_names_are_read_without_git_path_quoting(self):
        root = self.repo()
        self.upstream(
            {
                "Plain.kt": "package upstream\nclass Plain\n",
                "Café.kt": "package upstream\nclass Café\n",
                'Quote"Back\\slash.kt': "package upstream\nclass Unusual\n",
            }
        )
        sources = p.upstream_sources(root)
        self.assertEqual(
            {Path(path).name for path in sources},
            {"Plain.kt", "Café.kt", 'Quote"Back\\slash.kt'},
        )
        self.assertEqual(
            set(
                p.graph(
                    {
                        **sources,
                        "Use.kt": "package use\nimport upstream.Café\nclass Use",
                    }
                )
            ),
            {("use", "upstream")},
        )

    def test_upstream_inventory_rejects_paths_outside_its_copy_root(self):
        root = self.repo()
        repository = self.upstream({"One.kt": "package upstream\nclass One"})
        original_git = p.git

        def list_invalid_path(directory, *args):
            if directory == repository and args[0] == "ls-tree":
                return p.UPSTREAM_KOTLIN + "../Escaped.kt\0"
            return original_git(directory, *args)

        with mock.patch.object(p, "git", side_effect=list_invalid_path):
            with self.assertRaisesRegex(
                ValueError, "invalid upstream Kotlin path"
            ):
                p.upstream_sources(root)

    def test_upstream_copy_roots_must_match_the_build(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream\nclass Plain\n"})
        build = root / p.TERMLIB_BUILD
        original = build.read_text()
        for before, after in [
            (
                "../../third_party/termlib/lib/src/main/java",
                "../../third_party/termlib/other",
            ),
            ('dir("patches")', 'dir("other-patches")'),
        ]:
            with self.subTest(after=after):
                build.write_text(original.replace(before, after))
                with self.assertRaisesRegex(
                    ValueError, "must match package checker root"
                ):
                    p.upstream_sources(root)

    def test_upstream_copy_roots_reject_extra_unsupported_setters(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream\nclass Plain\n"})
        build = root / p.TERMLIB_BUILD
        original = build.read_text()
        for name in ("upstreamDirectory", "patchDirectory"):
            with self.subTest(name=name):
                build.write_text(
                    original.replace(
                        "\n    patchDirectory.set(",
                        f"\n    {name}.set(otherProvider)\n    patchDirectory.set(",
                    )
                )
                with self.assertRaisesRegex(
                    ValueError, f"set {name} from one literal"
                ):
                    p.upstream_sources(root)

    def test_upstream_copy_roots_accept_ktfmt_trailing_comma(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream\nclass Plain\n"})
        build = root / p.TERMLIB_BUILD
        build.write_text(
            build.read_text().replace(
                'upstreamDirectory.set(layout.projectDirectory.dir("../../third_party/termlib/lib/src/main/java"))',
                "upstreamDirectory.set(\n"
                '        layout.projectDirectory.dir("../../third_party/termlib/lib/src/main/java"),\n'
                "    )",
            )
        )
        self.assertEqual(
            {Path(path).name for path in p.upstream_sources(root)}, {"Plain.kt"}
        )

    def test_upstream_gitlink_must_be_a_submodule(self):
        root = self.repo()
        self.write("termlib", "not a gitlink", "third_party")
        self.commit()
        with self.assertRaisesRegex(ValueError, "must be a pinned submodule"):
            p.upstream_sources(root)

    def test_upstream_missing_pin_names_the_update_command(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream\nclass Plain\n"})
        subprocess.run(
            [
                "git",
                "update-index",
                "--cacheinfo",
                f"160000,{'1' * 40},{p.TERMLIB}",
            ],
            cwd=root,
            check=True,
        )
        with self.assertRaisesRegex(
            ValueError,
            "lacks pinned commit.*git submodule update --init --recursive",
        ):
            p.upstream_sources(root)

    def test_upstream_patch_series_rejects_directory_entries(self):
        root = self.repo()
        self.upstream({"Plain.kt": "package upstream\nclass Plain\n"})
        self.write("series", "nested/hook.patch\n", p.TERMLIB_PATCHES)
        with self.assertRaisesRegex(
            ValueError, "expected a numbered patch filename: nested/hook.patch"
        ):
            p.upstream_sources(root)

    def test_committed_ratchet_base_requires_kotlin_excludes(self):
        root = self.repo()
        self.upstream({"Original.kt": "class Original\n"})
        (root / p.TERMLIB_PATCHES / "kotlin-excludes").unlink()
        self.commit()
        self.write("kotlin-excludes", "", p.TERMLIB_PATCHES)
        self.assertEqual(
            ["class Original\n"], list(p.upstream_sources(root).values())
        )
        with self.assertRaisesRegex(OSError, "kotlin-excludes"):
            p.upstream_sources(root, "HEAD")

    def test_build_and_checker_read_the_exclusions_from_the_series_directory(
        self,
    ):
        root = self.repo()
        self.upstream(
            {"One.kt": "package upstream", "Two.kt": "package excluded"}
        )
        self.write("kotlin-excludes", "Two.kt\n", p.TERMLIB_PATCHES)
        self.assertEqual(
            {"One.kt"}, {Path(name).name for name in p.upstream_sources(root)}
        )
        (root / p.TERMLIB_PATCHES / "kotlin-excludes").unlink()
        with self.assertRaisesRegex(OSError, "kotlin-excludes"):
            p.upstream_sources(root)

    def test_upstream_build_requires_its_gitlink(self):
        root = self.repo()
        self.write(
            "build.gradle.kts",
            "class PreparePatchedTermlibSources",
            "android/termlib",
        )
        with self.assertRaisesRegex(
            ValueError, "requires the pinned third_party/termlib gitlink"
        ):
            p.upstream_sources(root)
        self.commit()
        with self.assertRaisesRegex(
            ValueError, "requires the pinned third_party/termlib gitlink"
        ):
            p.upstream_sources(root, "HEAD")

    def test_terminal_variant_sources_fail_closed(self):
        root = self.repo()
        self.allow([["a", "b"], ["b", "a"]])
        for source_set, suffix in [
            ("debug", "kt"),
            ("coverage", "java"),
            ("release", "kts"),
        ]:
            with self.subTest(source_set=source_set):
                directory = f"android/termlib/src/{source_set}/kotlin"
                self.write(
                    "Hidden." + suffix,
                    "package hidden\nclass Hidden",
                    directory,
                )
                with self.assertRaisesRegex(ValueError, directory):
                    p.check(root, "HEAD")
                (root / directory / ("Hidden." + suffix)).unlink()

    def test_sources_and_git_are_utf8_even_in_a_non_utf8_locale(self):
        root = self.repo()
        self.write("A.kt", "package a\nimport b.B\n// café 🌍\nclass A\n")
        self.commit()
        self.allow([["a", "b"], ["b", "a"]])
        result = subprocess.run(
            [
                sys.executable,
                "-c",
                "from pathlib import Path; import sys; sys.path.insert(0, sys.argv[1]); "
                'import package_cycles as p; print(p.check(Path(sys.argv[2]), "HEAD"))',
                str(Path(__file__).resolve().parent),
                str(root),
            ],
            env=dict(
                os.environ, LC_ALL="C", PYTHONUTF8="0", PYTHONCOERCECLOCALE="0"
            ),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            encoding="utf-8",
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "(2, 2)")

    def test_malformed_allowance_and_missing_base(self):
        root = self.repo()
        for text in [
            "{}",
            '{"cyclic_edges": [1]}',
            '{"cyclic_edges": [["a", "b"], ["a", "b"]]}',
        ]:
            with self.assertRaises(ValueError):
                p.allowance(text)
        self.allow([])
        with self.assertRaises(subprocess.CalledProcessError):
            p.check(root, "missing-base")

    def test_a_tree_is_not_a_valid_base(self):
        root = self.repo()
        self.allow([])
        tree = subprocess.check_output(
            ["git", "write-tree"], cwd=root, text=True
        ).strip()
        with self.assertRaises(subprocess.CalledProcessError):
            p.check(root, tree)
