"""Check the repository's Kotlin inventory and import rules."""

import contextlib
import io
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import kotlin_format


class KotlinFormatTest(unittest.TestCase):
    def test_inventory_includes_owned_kotlin_scripts_outside_android(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / ".gitignore").write_text("scripts/jvm/ignored/\n")
            tracked = [
                "build.gradle.kts",
                "android/app/build.gradle.kts",
                "examples/Kotlin example.kt",
                "scripts/build/version.main.kts",
                "scripts/generated/HandWritten.kt",
            ]
            new_script = "scripts/jvm/review-example.main.kts"
            excluded = [
                "android/app/build/Generated.kt",
                "android/app/build/generated/Bindings.kt",
                "android/core/generated/Bindings.kt",
                "third_party/embedded/KotlinLibrary.kt",
                "vendor/another/Imported.kt",
                ".gradle/init.kts",
                ".kotlin/Cache.kt",
            ]
            ignored = "scripts/jvm/ignored/Test.kt"
            for name in [*tracked, new_script, *excluded, ignored]:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(
                    ""
                    if name in tracked
                    and name != "scripts/build/version.main.kts"
                    else "import example.*\n"
                )
            subprocess.run(
                [
                    "git",
                    "-C",
                    str(root),
                    "add",
                    "-f",
                    "--",
                    *tracked,
                    *excluded,
                ],
                check=True,
                timeout=10,
            )

            self.assertEqual(
                sorted([*tracked, new_script]),
                kotlin_format.owned_kotlin_files(root),
            )
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(1, kotlin_format.check_imports(root))
            self.assertEqual(
                f"Use explicit Kotlin imports in scripts/build/version.main.kts:1, {new_script}:1\n",
                errors.getvalue(),
            )

    def test_rejects_a_wildcard_import_with_or_without_spacing(self):
        text = "package example\nimport org.example.*\nimport org.`when` . list . *\nimport org.example.format"
        self.assertEqual(([2, 3], []), kotlin_format.import_issues(text))

    def test_ignores_imports_in_comments_and_literal_text(self):
        text = '''package example
// import text.*
/*
    import text.*
*/
val source = """
    import text.*
"""
'''
        self.assertEqual(([], []), kotlin_format.import_issues(text))

    def test_reports_imports_referenced_only_by_their_fully_qualified_name(
        self,
    ):
        text = """\
package example
import android.os.Build
import library.Panel
val build: android /* trivia */ . os.Build? = null
val panel: library.Panel? = null
"""
        self.assertEqual(([], [2, 3]), kotlin_format.import_issues(text))

    def test_reports_fully_qualified_types_in_extension_receivers(self):
        name = "com.tntmux.ffi.SessionIdentity"
        declarations = (
            f"private fun {name}.toTarget() = this",
            f"private val {name}?.target get() = this",
            f"private var {name}.counter: Int\n    get() = 0\n    set(value) {{}}",
        )
        for declaration in declarations:
            with self.subTest(declaration=declaration):
                text = f"package com.tntmux.core.tmux\nimport {name}\n\n{declaration}\n"
                self.assertEqual(([], [2]), kotlin_format.import_issues(text))

    def test_owned_classifier_stays_known_beside_type_and_intermediate_qualifier_uses(
        self,
    ):
        package = "com.tntmux.core.workspace"
        name = f"{package}.TileEnergy"
        sources = [
            kotlin_format.parse_source(
                f"package {package}\ninterface TileEnergy {{ object None : TileEnergy }}\n"
            ),
            kotlin_format.parse_source(
                f"package {package}\nval delegate = object : {name} by {name}.None {{}}\n"
            ),
        ]
        use = f"package com.tntmux.diagnostics\nimport {name}\nval empty = {name}.None\n"
        known = kotlin_format.non_extension_symbols(sources, ())
        self.assertEqual(([], [2]), kotlin_format.import_issues(use, known))

        sources.append(
            kotlin_format.parse_source(
                f"package {package}\nval String.TileEnergy get() = this\n"
            )
        )
        known = kotlin_format.non_extension_symbols(sources, ())
        self.assertEqual(([], []), kotlin_format.import_issues(use, known))

    def test_platform_archives_identify_classifiers_without_guessing_from_capitalization(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            sdk = root / "sdk"
            jdk = root / "jdk"
            catalog = root / "android/gradle/libs.versions.toml"
            catalog.parent.mkdir(parents=True)
            catalog.write_text(
                '[versions]\nandroid-compile-sdk = "37"\nandroid-compile-sdk-minor = "2"\n'
            )
            pinned = sdk / "platforms/android-37.2/android.jar"
            for path, entries in (
                (
                    pinned,
                    [
                        "android/os/Build.class",
                        "android/content/ClipboardManager.class",
                    ],
                ),
                (
                    sdk / "platforms/android-36/android.jar",
                    ["android/extension/Panel.class"],
                ),
                (jdk / "jmods/java.base.jmod", ["classes/java/io/File.class"]),
            ):
                path.parent.mkdir(parents=True)
                with ZipFile(path, "w") as archive:
                    for entry in entries:
                        archive.writestr(entry, b"")
            script = root / "scripts/jvm/AndroidVersion.main.kts"
            script.parent.mkdir(parents=True)
            script.write_text("""\
import android.os.Build
import android.content.ClipboardManager
import java.io.File
import android.extension.Panel
val sdk = android.os.Build.VERSION.SDK_INT
val clipboard = android.content.ClipboardManager::class.java
val file = java.io.File(".")
val panel = android.extension.Panel()
""")
            with (
                patch.dict(
                    os.environ,
                    ANDROID_HOME=str(sdk),
                    JAVA_HOME=str(jdk),
                    GITHUB_ACTIONS="true",
                ),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py", "--check-imports"]),
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertEqual(
                    "Remove imports used only with their fully qualified name in "
                    + ", ".join(
                        f"scripts/jvm/AndroidVersion.main.kts:{line}"
                        for line in (1, 2, 3)
                    )
                    + "\n",
                    errors.getvalue(),
                )
                pinned.unlink()
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertIn("pinned Android SDK", errors.getvalue())

    def test_preserves_extension_imports_that_look_like_qualified_calls(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "Library.kt").write_text(
                "package library\nfun String.status() = length\nfun String.Panel() = uppercase()\n"
            )
            (root / "Binding.kt").write_text('package app\nval library = "x"\n')
            (root / "Use.kt").write_text(
                "package app\nimport library.Panel\nimport library.status\n"
                "val result = library.status() to library.Panel()\n"
            )
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(
                    0, kotlin_format.check_imports(root), errors.getvalue()
                )

    def test_preserves_an_uncertain_call_after_elvis(self):
        text = """\
import library.Panel
val result = other ?: library.Panel()
"""
        self.assertEqual(([], []), kotlin_format.import_issues(text))

    def test_reports_a_qualified_call_to_an_unambiguous_owned_function(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            provider = root / "Reach.kt"
            provider.write_text(
                "package com.tntmux.test\nfun tailnetReach() = 1\n"
            )
            (root / "Use.kt").write_text(
                "package app\nimport com.tntmux.test.tailnetReach\n"
                "val result = com.tntmux.test.tailnetReach()\n"
            )
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(1, kotlin_format.check_imports(root))
            self.assertIn("Use.kt:2", errors.getvalue())

            with provider.open("a") as source:
                source.write("fun String.tailnetReach() = length\n")
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(
                    0, kotlin_format.check_imports(root), errors.getvalue()
                )

    def test_preserves_imports_used_by_unqualified_calls_and_callable_references(
        self,
    ):
        text = """\
import example.decorate
import example.number
import example.status
val qualified = example.decorate("x")
val extension = "x".decorate()
val sameNumber = example.number()
val numberProvider = ::number
val qualifiedStatus = example.status()
val unqualifiedStatus = status()
"""
        known = {
            ("example", ".", name) for name in ("decorate", "number", "status")
        }
        self.assertEqual(([], []), kotlin_format.import_issues(text, known))

    def test_preserves_imports_used_by_aliases_templates_and_kdoc(self):
        text = """\
import android.os.Build
import other.Trace as LocalTrace
import library.State
import library.UnknownState
/**
 * A [State] snapshot.
 * @see UnknownState
 */
val state = library.State()
val unknown = library.UnknownState()
val summary = "SDK ${Build.VERSION.SDK_INT} and ${android.os.Build.MODEL}"
val trace = LocalTrace(other.Trace())
"""
        known = {
            ("android", ".", "os", ".", "Build"),
            ("library", ".", "State"),
            ("library", ".", "UnknownState"),
        }
        self.assertEqual(([], []), kotlin_format.import_issues(text, known))

    def test_preserves_imports_that_may_resolve_an_operator_or_a_shadowed_qualifier(
        self,
    ):
        text = """\
import example.get
import library.state
val fixed = example.get(2)
val indexed = list[2]
fun readState(library: Tool) = library.state()
"""
        known = {("example", ".", "get"), ("library", ".", "state")}
        self.assertEqual(([], []), kotlin_format.import_issues(text, known))

    def test_checks_imports_in_a_script_after_a_shebang_and_a_semicolon(self):
        text = """\
#!/usr/bin/env -S kotlin -J'-Xmx2048m'
import library.*; import android.os.Build
val build: android.os.Build? = null
"""
        self.assertEqual(([2], [2]), kotlin_format.import_issues(text))
