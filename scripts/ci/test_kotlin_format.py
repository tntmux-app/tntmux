"""Check the repository's Kotlin inventory, import rules, and `ktfmt` runner."""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))
import kotlin_format


def _sha256(data):
    return hashlib.sha256(data).hexdigest()


def _write_cached_jar(
    gradle_home, group, artifact, version, content, hash_dir="abc123"
):
    jar_path = (
        Path(gradle_home)
        / "caches"
        / "modules-2"
        / "files-2.1"
        / group
        / artifact
        / version
        / hash_dir
        / f"{artifact}-{version}.jar"
    )
    jar_path.parent.mkdir(parents=True, exist_ok=True)
    jar_path.write_bytes(content)
    return jar_path, _sha256(content)


def _write_lockfile(root, entries):
    lines = ["# Gradle lockfile", *entries, "empty=", ""]
    (Path(root) / "gradle.lockfile").write_text(
        "\n".join(lines), encoding="utf-8"
    )


def _write_metadata(
    root,
    components,
    *,
    verify_metadata="true",
    trusted_artifacts=False,
):
    lines = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">',
        "   <configuration>",
        f"      <verify-metadata>{verify_metadata}</verify-metadata>",
        "      <verify-signatures>false</verify-signatures>",
    ]
    if trusted_artifacts:
        lines.append("      <trusted-artifacts/>")
    lines.extend(["   </configuration>", "   <components>"])
    for group, name, version, artifacts in components:
        lines.append(
            f'      <component group="{group}" name="{name}" version="{version}">'
        )
        for filename, hashes in artifacts:
            lines.append(f'         <artifact name="{filename}">')
            for digest in hashes:
                lines.append(f'            <sha256 value="{digest}"/>')
            lines.append("         </artifact>")
        lines.append("      </component>")
    lines.extend(["   </components>", "</verification-metadata>", ""])
    metadata = Path(root) / "gradle" / "verification-metadata.xml"
    metadata.parent.mkdir(parents=True, exist_ok=True)
    metadata.write_text("\n".join(lines), encoding="utf-8")


def _write_stub_java(
    jdk_root,
    *,
    exit_code=0,
    stdout_lines=(),
    stderr_text="",
    record_path=None,
):
    bin_dir = Path(jdk_root) / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    helper = bin_dir / "stub_java.py"
    helper.write_text(
        "import json, sys\n"
        f"record = {str(record_path) if record_path else ''!r}\n"
        "if record:\n"
        "    with open(record, 'w', encoding='utf-8') as handle:\n"
        "        json.dump(sys.argv[1:], handle)\n"
        f"for line in {list(stdout_lines)!r}:\n"
        "    sys.stdout.write(line + '\\n')\n"
        f"stderr_text = {stderr_text!r}\n"
        "if stderr_text:\n"
        "    sys.stderr.write(stderr_text)\n"
        f"raise SystemExit({exit_code})\n",
        encoding="utf-8",
    )
    java = bin_dir / "java"
    java.write_text(
        "#!/bin/sh\n"
        f'exec {shlex.quote(sys.executable)} {shlex.quote(str(helper))} "$@"\n',
        encoding="utf-8",
    )
    java.chmod(0o755)
    return java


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

    def test_parses_formatter_lockfile_and_rejects_malformed_coordinates(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            _write_lockfile(
                root,
                [
                    "com.example:other:1.0=classpath",
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                    "com.example:shared:2.0=other,formatterEngine",
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                ],
            )
            self.assertEqual(
                (
                    ("org.jetbrains.kotlinx", "ktfmt", "0.65"),
                    ("com.example", "shared", "2.0"),
                ),
                kotlin_format.parse_formatter_lockfile(
                    root / "gradle.lockfile"
                ),
            )
            for bad in (
                "org.jetbrains.kotlinx:ktfmt=formatterEngine",
                "org.jetbrains.kotlinx:..:0.65=formatterEngine",
                "org.jetbrains.kotlinx:ktfmt/bad:0.65=formatterEngine",
            ):
                with self.subTest(bad=bad):
                    _write_lockfile(root, [bad])
                    with self.assertRaises(
                        kotlin_format.FormatterVerificationError
                    ):
                        kotlin_format.parse_formatter_lockfile(
                            root / "gradle.lockfile"
                        )

            (root / "gradle.lockfile").write_bytes(b"\xff\xfe")
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_formatter_lockfile(root / "gradle.lockfile")

    def test_parses_verification_metadata_and_rejects_weakened_pins(self):
        sha_a = _sha256(b"a")
        sha_b = _sha256(b"b")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [sha_a, sha_b])],
                    )
                ],
            )
            pins = kotlin_format.parse_verification_metadata(
                root / "gradle/verification-metadata.xml"
            )
            self.assertEqual(
                frozenset({sha_a, sha_b}),
                pins[
                    ("org.jetbrains.kotlinx", "ktfmt", "0.65", "ktfmt-0.65.jar")
                ],
            )

            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [sha_a])],
                    )
                ],
                verify_metadata="false",
            )
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                )

            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [sha_a])],
                    )
                ],
                trusted_artifacts=True,
            )
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                )

            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", ["not-a-sha256"])],
                    )
                ],
            )
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                )

            (root / "gradle/verification-metadata.xml").write_text(
                "<verification-metadata>", encoding="utf-8"
            )
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                )

            (root / "gradle/verification-metadata.xml").write_text(
                '<other xmlns="https://schema.gradle.org/dependency-verification">'
                "<configuration><verify-metadata>true</verify-metadata></configuration>"
                "<components/></other>",
                encoding="utf-8",
            )
            with self.assertRaises(kotlin_format.FormatterVerificationError):
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                )

            (root / "gradle/verification-metadata.xml").write_text(
                '<verification-metadata xmlns="https://schema.gradle.org/dependency-verification">'
                "<configuration><verify-metadata>true</verify-metadata></configuration>"
                "<components/>"
                '<extra><component group="org.jetbrains.kotlinx" name="ktfmt" version="0.65">'
                f'<artifact name="ktfmt-0.65.jar"><sha256 value="{sha_a}"/></artifact>'
                "</component></extra>"
                "</verification-metadata>",
                encoding="utf-8",
            )
            self.assertEqual(
                {},
                kotlin_format.parse_verification_metadata(
                    root / "gradle/verification-metadata.xml"
                ),
            )

    def test_repo_lockfile_metadata_and_build_script_match_direct_ktfmt(self):
        coords = kotlin_format.parse_formatter_lockfile(
            kotlin_format.ROOT / "gradle.lockfile"
        )
        self.assertTrue(
            any(
                (group, artifact) == ("org.jetbrains.kotlinx", "ktfmt")
                for group, artifact, _ in coords
            )
        )
        pins = kotlin_format.parse_verification_metadata(
            kotlin_format.ROOT / "gradle/verification-metadata.xml"
        )
        for group, artifact, version in coords:
            jar_name = f"{artifact}-{version}.jar"
            with self.subTest(jar=jar_name):
                self.assertIn((group, artifact, version, jar_name), pins)

        build_script = (kotlin_format.ROOT / "build.gradle.kts").read_text(
            encoding="utf-8"
        )
        for required in (
            'commandLine("python3", kotlinFormat.asFile, "--list-files")',
            "target(files(kotlinSources))",
            "setBlockIndent(4)",
            "setContinuationIndent(4)",
            "setMaxWidth(100)",
            "setRemoveUnusedImports(true)",
            "KtfmtStep.Style.GOOGLE",
        ):
            with self.subTest(required=required):
                self.assertIn(required, build_script)

    def test_candidate_gradle_homes_prioritizes_env_ci_and_home(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            env_home = base / "env-gradle"
            cache_root = base / "build-cache"
            ci_home = cache_root / "ci" / "gradle"
            user_home = base / "home"
            dot_gradle = user_home / ".gradle"

            ktfmt_jar, ktfmt_sha = _write_cached_jar(
                env_home, "org.jetbrains.kotlinx", "ktfmt", "0.65", b"ktfmt"
            )
            ci_jar, ci_sha = _write_cached_jar(
                ci_home, "com.example", "ci-only", "1.0", b"ci-jar"
            )
            home_jar, home_sha = _write_cached_jar(
                dot_gradle, "com.example", "home-only", "2.0", b"home-jar"
            )
            _write_lockfile(
                root,
                [
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                    "com.example:ci-only:1.0=formatterEngine",
                    "com.example:home-only:2.0=formatterEngine",
                ],
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [ktfmt_sha])],
                    ),
                    (
                        "com.example",
                        "ci-only",
                        "1.0",
                        [("ci-only-1.0.jar", [ci_sha])],
                    ),
                    (
                        "com.example",
                        "home-only",
                        "2.0",
                        [("home-only-2.0.jar", [home_sha])],
                    ),
                ],
            )

            with patch.dict(
                os.environ,
                {
                    "GRADLE_USER_HOME": str(env_home),
                    "TNTMUX_BUILD_CACHE": str(cache_root),
                    "HOME": str(user_home),
                    "GITHUB_ACTIONS": "true",
                },
                clear=True,
            ):
                self.assertEqual(
                    (
                        env_home.resolve(),
                        ci_home.resolve(),
                        dot_gradle.resolve(),
                    ),
                    kotlin_format.candidate_gradle_homes(),
                )
                self.assertEqual(
                    (
                        ktfmt_jar.resolve(),
                        ci_jar.resolve(),
                        home_jar.resolve(),
                    ),
                    kotlin_format.resolve_verified_formatter_jars(root),
                )

            with patch.dict(
                os.environ,
                {
                    "GRADLE_USER_HOME": str(env_home),
                    "TNTMUX_BUILD_CACHE": str(cache_root),
                    "HOME": str(user_home),
                },
                clear=True,
            ):
                self.assertEqual(
                    (env_home.resolve(), dot_gradle.resolve()),
                    kotlin_format.candidate_gradle_homes(),
                )
                self.assertIsNone(
                    kotlin_format.resolve_verified_formatter_jars(root)
                )

            with patch.dict(
                os.environ,
                {
                    "GRADLE_USER_HOME": str(ci_home),
                    "TNTMUX_BUILD_CACHE": str(cache_root),
                    "HOME": str(user_home),
                    "GITHUB_ACTIONS": "true",
                },
                clear=True,
            ):
                self.assertEqual(
                    (ci_home.resolve(), dot_gradle.resolve()),
                    kotlin_format.candidate_gradle_homes(),
                )

    def test_sha256_mismatch_fails_closed_without_gradle_fallback(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "Sample.kt").write_text(
                "package example\nval value = 1\n", encoding="utf-8"
            )
            gradle_home = base / "gradle-home"
            user_home = base / "home"
            expected_ktfmt_sha = _sha256(b"real-ktfmt")
            expected_dep_sha = _sha256(b"real-dep")
            tampered_bytes = b"tampered-dep"
            actual_dep_sha = _sha256(tampered_bytes)

            _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlinx",
                "ktfmt",
                "0.65",
                b"real-ktfmt",
            )
            _write_cached_jar(
                gradle_home, "com.example", "dep", "1.0", tampered_bytes
            )
            _write_lockfile(
                root,
                [
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                    "com.example:dep:1.0=formatterEngine",
                ],
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [expected_ktfmt_sha])],
                    ),
                    (
                        "com.example",
                        "dep",
                        "1.0",
                        [("dep-1.0.jar", [expected_dep_sha])],
                    ),
                ],
            )

            env = {
                "GRADLE_USER_HOME": str(gradle_home),
                "HOME": str(user_home),
                "PATH": os.environ.get("PATH", ""),
            }
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check"
                ) as gradle_fallback,
                patch.object(kotlin_format, "run_direct_ktfmt") as direct_ktfmt,
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                message = errors.getvalue()
                self.assertIn("dep-1.0.jar", message)
                self.assertIn(expected_dep_sha, message)
                self.assertIn(actual_dep_sha, message)
                gradle_fallback.assert_not_called()
                direct_ktfmt.assert_not_called()

                # Even when an earlier jar is missing or a lower-priority home
                # holds a clean copy, a tampered jar still fails closed.
                _write_cached_jar(
                    user_home / ".gradle",
                    "com.example",
                    "dep",
                    "1.0",
                    b"real-dep",
                )
                ktfmt_cached = next(
                    (
                        gradle_home
                        / "caches/modules-2/files-2.1/org.jetbrains.kotlinx/ktfmt/0.65"
                    ).glob("*/*.jar")
                )
                ktfmt_cached.unlink()
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertIn("dep-1.0.jar", errors.getvalue())
                gradle_fallback.assert_not_called()
                direct_ktfmt.assert_not_called()

                # A cached jar without a SHA-256 pin also fails closed.
                _write_metadata(
                    root,
                    [
                        (
                            "org.jetbrains.kotlinx",
                            "ktfmt",
                            "0.65",
                            [("ktfmt-0.65.jar", [expected_ktfmt_sha])],
                        )
                    ],
                )
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertIn("Missing SHA-256 pin", errors.getvalue())
                gradle_fallback.assert_not_called()
                direct_ktfmt.assert_not_called()

    def test_missing_jar_or_missing_java_falls_back_to_gradle(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "Sample.kt").write_text(
                "package example\nval value = 1\n", encoding="utf-8"
            )
            gradle_home = base / "gradle-home"
            user_home = base / "home"
            _, ktfmt_sha = _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlinx",
                "ktfmt",
                "0.65",
                b"real-ktfmt",
            )
            dep_sha = _sha256(b"real-dep")
            _write_lockfile(
                root,
                [
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                    "com.example:dep:1.0=formatterEngine",
                ],
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [ktfmt_sha])],
                    ),
                    (
                        "com.example",
                        "dep",
                        "1.0",
                        [("dep-1.0.jar", [dep_sha])],
                    ),
                ],
            )

            env = {
                "GRADLE_USER_HOME": str(gradle_home),
                "HOME": str(user_home),
                "PATH": os.environ.get("PATH", ""),
            }
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check", return_value=0
                ) as gradle_fallback,
                patch.object(kotlin_format, "run_direct_ktfmt") as direct_ktfmt,
            ):
                self.assertEqual(0, kotlin_format.main())
                gradle_fallback.assert_called_once_with(root)
                direct_ktfmt.assert_not_called()

            # Once every jar is cached and verified, missing java still falls
            # back to Gradle.
            _write_cached_jar(
                gradle_home, "com.example", "dep", "1.0", b"real-dep"
            )
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(kotlin_format.shutil, "which", return_value=None),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check", return_value=7
                ) as gradle_fallback,
                patch.object(kotlin_format, "run_direct_ktfmt") as direct_ktfmt,
            ):
                self.assertEqual(7, kotlin_format.main())
                gradle_fallback.assert_called_once_with(root)
                direct_ktfmt.assert_not_called()

            # Confirm the Gradle fallback command matches spotlessCheck.
            completed = subprocess.CompletedProcess(args=[], returncode=0)
            with patch.object(
                kotlin_format.subprocess, "run", return_value=completed
            ) as mock_run:
                self.assertEqual(
                    0, kotlin_format.run_gradle_spotless_check(root)
                )
            mock_run.assert_called_once_with(
                [
                    str(root / "android/gradlew"),
                    "--no-daemon",
                    "--max-workers=1",
                    "--console=plain",
                    "spotlessCheck",
                ],
                cwd=root,
                check=False,
                timeout=300,
            )

    def test_default_mode_fails_on_imports_first_and_requires_sdk_in_ci(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            source = root / "Sample.kt"
            source.write_text("import example.*\n", encoding="utf-8")
            with (
                patch.dict(
                    os.environ,
                    {"PATH": os.environ.get("PATH", "")},
                    clear=True,
                ),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check"
                ) as gradle_fallback,
                patch.object(kotlin_format, "run_direct_ktfmt") as direct_ktfmt,
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertIn("Sample.kt:1", errors.getvalue())
                gradle_fallback.assert_not_called()
                direct_ktfmt.assert_not_called()

            source.write_text(
                "package example\nval value = 1\n", encoding="utf-8"
            )
            with (
                patch.dict(
                    os.environ,
                    {
                        "GITHUB_ACTIONS": "true",
                        "PATH": os.environ.get("PATH", ""),
                    },
                    clear=True,
                ),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check"
                ) as gradle_fallback,
                patch.object(kotlin_format, "run_direct_ktfmt") as direct_ktfmt,
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertIn("pinned Android SDK", errors.getvalue())
                gradle_fallback.assert_not_called()
                direct_ktfmt.assert_not_called()

    def test_direct_ktfmt_uses_exact_list_files_inventory_including_spaces(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / ".gitignore").write_text(
                "scripts/jvm/ignored/\n", encoding="utf-8"
            )
            owned = [
                "-leading-dash.kt",
                "android/app/build.gradle.kts",
                "build.gradle.kts",
                "examples/Kotlin example.kt",
                "scripts/build/version.main.kts",
            ]
            excluded = [
                ".ci/Generated.kt",
                ".gradle/init.kts",
                ".kotlin/Cache.kt",
                "android/app/build/Generated.kt",
                "android/core/generated/Bindings.kt",
                "scripts/jvm/ignored/Ignored.kt",
                "target/debug/Output.kt",
                "third_party/embedded/Vendor.kt",
                "vendor/other/Imported.kt",
            ]
            for name in [*owned, *excluded]:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(
                    "package example\nval value = 1\n", encoding="utf-8"
                )
            subprocess.run(
                [
                    "git",
                    "-C",
                    str(root),
                    "add",
                    "-f",
                    "--",
                    *owned,
                    *[
                        name
                        for name in excluded
                        if name != "scripts/jvm/ignored/Ignored.kt"
                    ],
                ],
                check=True,
                timeout=10,
            )

            gradle_home = base / "gradle-home"
            user_home = base / "home"
            jdk_root = base / "jdk"
            record_path = base / "java-argv.json"
            ktfmt_jar, ktfmt_sha = _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlinx",
                "ktfmt",
                "0.65",
                b"real-ktfmt",
            )
            stdlib_jar, stdlib_sha = _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlin",
                "kotlin-stdlib",
                "2.4.10",
                b"real-stdlib",
            )
            _write_lockfile(
                root,
                [
                    "org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine",
                    "org.jetbrains.kotlin:kotlin-stdlib:2.4.10=formatterEngine",
                ],
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [ktfmt_sha])],
                    ),
                    (
                        "org.jetbrains.kotlin",
                        "kotlin-stdlib",
                        "2.4.10",
                        [("kotlin-stdlib-2.4.10.jar", [stdlib_sha])],
                    ),
                ],
            )
            _write_stub_java(jdk_root, exit_code=0, record_path=record_path)

            env = {
                "GRADLE_USER_HOME": str(gradle_home),
                "HOME": str(user_home),
                "JAVA_HOME": str(jdk_root),
                "PATH": os.environ.get("PATH", ""),
            }
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check"
                ) as gradle_fallback,
            ):
                with (
                    patch("sys.argv", ["kotlin_format.py", "--list-files"]),
                    contextlib.redirect_stdout(io.StringIO()) as listed,
                ):
                    self.assertEqual(0, kotlin_format.main())
                spotless_files = [
                    name for name in listed.getvalue().split("\0") if name
                ]
                self.assertEqual(sorted(owned), spotless_files)

                with (
                    patch("sys.argv", ["kotlin_format.py"]),
                    contextlib.redirect_stderr(io.StringIO()) as errors,
                ):
                    self.assertEqual(0, kotlin_format.main(), errors.getvalue())
                gradle_fallback.assert_not_called()

            argv = json.loads(record_path.read_text(encoding="utf-8"))
            expected_cp = os.pathsep.join(
                [str(ktfmt_jar.resolve()), str(stdlib_jar.resolve())]
            )
            self.assertEqual(
                [
                    "-Xmx768m",
                    "-cp",
                    expected_cp,
                    "org.jetbrains.kotlinx.ktfmt.cli.Main",
                    "--kotlinlang-style",
                    "--dry-run",
                    "--set-exit-if-changed",
                    "./-leading-dash.kt",
                    "android/app/build.gradle.kts",
                    "build.gradle.kts",
                    "examples/Kotlin example.kt",
                    "scripts/build/version.main.kts",
                ],
                argv,
            )

    def test_direct_ktfmt_reports_unformatted_files_and_apply_hint(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "examples").mkdir()
            (root / "examples/Kotlin example.kt").write_text(
                "val value=1\n", encoding="utf-8"
            )
            gradle_home = base / "gradle-home"
            user_home = base / "home"
            jdk_root = base / "jdk"
            _, ktfmt_sha = _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlinx",
                "ktfmt",
                "0.65",
                b"real-ktfmt",
            )
            _write_lockfile(
                root, ["org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine"]
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [ktfmt_sha])],
                    )
                ],
            )
            _write_stub_java(
                jdk_root,
                exit_code=1,
                stdout_lines=[
                    "examples/Kotlin example.kt",
                    "./-leading-dash.kt",
                ],
                stderr_text="examples/Broken.kt:1:1: error: parse failure\n",
            )

            env = {
                "GRADLE_USER_HOME": str(gradle_home),
                "HOME": str(user_home),
                "JAVA_HOME": str(jdk_root),
                "PATH": os.environ.get("PATH", ""),
            }
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
            output = errors.getvalue()
            self.assertIn(
                "examples/Broken.kt:1:1: error: parse failure", output
            )
            self.assertIn(
                "Kotlin files need formatting:\n"
                "  -leading-dash.kt\n"
                "  examples/Kotlin example.kt\n"
                "Run 'android/gradlew spotlessApply' to format them.",
                output,
            )

    def test_checks_line_one_wildcard_import_with_utf8_bom_and_crlf(self):
        self.assertEqual(
            ([1], []), kotlin_format.import_issues("\ufeffimport example.*\n")
        )
        self.assertEqual(
            ([1], []), kotlin_format.import_issues("\ufeffimport example.*\r\n")
        )
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "BomWildcard.kt").write_bytes(
                b"\xef\xbb\xbfimport example.*\r\n"
            )
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(1, kotlin_format.check_imports(root))
            self.assertEqual(
                "Use explicit Kotlin imports in BomWildcard.kt:1\n",
                errors.getvalue(),
            )

    def test_direct_ktfmt_rejects_crlf_cr_mixed_eol_and_utf8_bom(self):
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            root = base / "repo"
            root.mkdir()
            subprocess.run(
                ["git", "init", "-q", str(root)], check=True, timeout=10
            )
            (root / "Clean.kt").write_bytes(
                b"package example\n\nval clean = 1\n"
            )
            (root / "Crlf.kt").write_bytes(
                b"package example\r\n\r\nval crlf = 1\r\n"
            )
            (root / "BareCr.kt").write_bytes(b"package example\r\rval cr = 1\r")
            (root / "Mixed.kt").write_bytes(
                b"package example\n\r\nval mixed = 1\n"
            )
            (root / "Bom.kt").write_bytes(
                b"\xef\xbb\xbfpackage example\n\nval bom = 1\n"
            )
            (root / "Style.kt").write_bytes(b"package example\n\nval s=1\n")

            gradle_home = base / "gradle-home"
            user_home = base / "home"
            jdk_root = base / "jdk"
            _, ktfmt_sha = _write_cached_jar(
                gradle_home,
                "org.jetbrains.kotlinx",
                "ktfmt",
                "0.65",
                b"real-ktfmt",
            )
            _write_lockfile(
                root, ["org.jetbrains.kotlinx:ktfmt:0.65=formatterEngine"]
            )
            _write_metadata(
                root,
                [
                    (
                        "org.jetbrains.kotlinx",
                        "ktfmt",
                        "0.65",
                        [("ktfmt-0.65.jar", [ktfmt_sha])],
                    )
                ],
            )
            _write_stub_java(jdk_root, exit_code=0)

            env = {
                "GRADLE_USER_HOME": str(gradle_home),
                "HOME": str(user_home),
                "JAVA_HOME": str(jdk_root),
                "PATH": os.environ.get("PATH", ""),
            }
            with (
                patch.dict(os.environ, env, clear=True),
                patch.object(kotlin_format, "ROOT", root),
                patch("sys.argv", ["kotlin_format.py"]),
                patch.object(
                    kotlin_format, "run_gradle_spotless_check"
                ) as gradle_fallback,
            ):
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertEqual(
                    "Kotlin files need formatting:\n"
                    "  BareCr.kt\n"
                    "  Bom.kt\n"
                    "  Crlf.kt\n"
                    "  Mixed.kt\n"
                    "Run 'android/gradlew spotlessApply' to format them.\n",
                    errors.getvalue(),
                )
                gradle_fallback.assert_not_called()

                # Combine raw EOL/BOM violations with ktfmt output without duplicates.
                _write_stub_java(
                    jdk_root,
                    exit_code=1,
                    stdout_lines=["Style.kt", "Crlf.kt"],
                )
                with contextlib.redirect_stderr(io.StringIO()) as errors:
                    self.assertEqual(1, kotlin_format.main())
                self.assertEqual(
                    "Kotlin files need formatting:\n"
                    "  BareCr.kt\n"
                    "  Bom.kt\n"
                    "  Crlf.kt\n"
                    "  Mixed.kt\n"
                    "  Style.kt\n"
                    "Run 'android/gradlew spotlessApply' to format them.\n",
                    errors.getvalue(),
                )
                gradle_fallback.assert_not_called()
