"""Module package ownership is enforced without Gradle or Android tools."""

from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import module_packages as policy


class ModulePackagesTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        (self.root / "android").mkdir()
        self.projects = []

    def module(self, project, namespace=None, jvm=False):
        self.projects.append(project)
        (self.root / "android/settings.gradle.kts").write_text(
            "include(" + ", ".join('"' + p + '"' for p in self.projects) + ")\n"
        )
        directory = self.root / "android" / project.strip(":").replace(":", "/")
        directory.mkdir(parents=True, exist_ok=True)
        build = (
            'plugins { id("tntmux.jvm-library") }\n'
            if jvm
            else 'plugins { id("com.android.library") }\nandroid { namespace = "'
            + (namespace or policy.expected_namespace(project))
            + '" }\n'
        )
        (directory / "build.gradle.kts").write_text(build)
        return directory

    def source(
        self,
        directory,
        package,
        source_set="main",
        name="Record",
        language="kotlin",
    ):
        file = (
            directory
            / f"src/{source_set}/{language}"
            / package.replace(".", "/")
            / (name + ".kt")
        )
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text("package " + package + "\nclass " + name + "\n")
        return file

    def test_android_and_jvm_modules_allow_their_own_packages_and_descendants(
        self,
    ):
        for project, jvm in [
            (":feature:desktop", False),
            (":core:model", True),
            (":core:input", True),
            (":core:workspace", False),
            (":terminal:engine", False),
        ]:
            directory = self.module(project, jvm=jvm)
            for source_set in ["main", "test", "androidTest", "testFixtures"]:
                self.source(
                    directory,
                    policy.expected_namespace(project) + ".detail",
                    source_set,
                )
        self.assertEqual([], policy.check(self.root))

    def test_foreign_packages_in_every_source_set_and_kotlin_under_java_are_rejected(
        self,
    ):
        directory = self.module(":feature:desktop")
        for source_set in [
            "main",
            "test",
            "androidTest",
            "testFixtures",
            "debug",
        ]:
            self.source(directory, "com.tntmux.feature.hosts", source_set)
        self.source(
            directory, "com.tntmux.feature.hosts", "main", language="java"
        )
        errors = policy.check(self.root)
        self.assertEqual(6, len(errors))
        self.assertTrue(
            all("is outside :feature:desktop" in error for error in errors)
        )

    def test_app_owns_exactly_the_root_but_does_not_conflict_with_libraries(
        self,
    ):
        app = self.module(":app")
        self.module(":core:model", jvm=True)
        self.source(app, "com.tntmux")
        self.assertEqual([], policy.check(self.root))
        self.source(app, "com.tntmux.core.model", "test")
        self.assertEqual(1, len(policy.check(self.root)))

    def test_duplicate_module_namespaces_are_rejected_even_with_app(self):
        self.module(":app")
        self.module(":feature:wrong", "com.tntmux")
        self.assertTrue(any("overlap" in e for e in policy.check(self.root)))

    def test_same_leaf_name_in_core_and_feature_gets_distinct_namespaces(self):
        self.module(":core:keys")
        self.module(":feature:keys")
        self.assertEqual(
            "com.tntmux.core.keys", policy.expected_namespace(":core:keys")
        )
        self.assertEqual(
            "com.tntmux.feature.keys",
            policy.expected_namespace(":feature:keys"),
        )
        self.assertEqual([], policy.check(self.root))

    def test_a_namespace_without_its_group_is_rejected(self):
        self.module(":feature:desktop", "com.tntmux.desktop")
        self.assertEqual(
            [
                ":feature:desktop: namespace com.tntmux.desktop must be com.tntmux.feature.desktop"
            ],
            policy.check(self.root),
        )

    def test_a_pure_jvm_module_owns_only_the_package_of_its_whole_path(self):
        directory = self.module(":core:model", jvm=True)
        self.source(directory, "com.tntmux.model")
        self.assertEqual(
            [
                "android/core/model/src/main/kotlin/com/tntmux/model/Record.kt: package "
                "com.tntmux.model is outside :core:model (com.tntmux.core.model)"
            ],
            policy.check(self.root),
        )

    def test_a_group_module_overlaps_its_children(self):
        self.module(":core", "com.tntmux.core")
        self.module(":core:model", jvm=True)
        self.assertEqual(
            [
                "module namespaces overlap: :core (com.tntmux.core) and :core:model "
                "(com.tntmux.core.model)"
            ],
            policy.check(self.root),
        )

    def test_implicitly_included_parent_with_a_build_file_is_also_a_module(
        self,
    ):
        child = self.module(":core:model", jvm=True)
        self.assertEqual([":core:model"], policy.modules(self.root))
        (child.parent / "build.gradle.kts").write_text(
            'plugins { id("tntmux.jvm-library") }\n'
        )
        self.assertEqual([":core", ":core:model"], policy.modules(self.root))
        self.assertIn("module namespaces overlap", policy.check(self.root)[0])

    def test_nested_namespaces_are_rejected_but_sibling_prefixes_are_not(self):
        self.module(":core:input")
        self.module(":core:inputs")
        self.assertEqual([], policy.check(self.root))
        self.module(":feature:nested", "com.tntmux.core.input.nested")
        self.assertTrue(any("overlap" in e for e in policy.check(self.root)))

    def test_namespace_must_match_the_module_name(self):
        self.module(":terminal:termlib", "com.tntmux.terminal.engine")
        self.assertEqual(
            [
                ":terminal:termlib: namespace com.tntmux.terminal.engine must be com.tntmux.terminal.termlib"
            ],
            policy.check(self.root),
        )

    def test_legacy_termlib_exception_only_accepts_existing_paths_and_packages(
        self,
    ):
        directory = self.module(":termlib", "org.connectbot.terminal")
        self.source(directory, "org.connectbot.terminal")
        file = self.source(
            directory, "com.tntmux.terminal.gl", name="TerminalGlScene"
        )
        self.assertEqual([], policy.check(self.root))
        self.source(
            directory, "com.tntmux.terminal.gl", name="NewMisplacedFile"
        )
        self.assertEqual(1, len(policy.check(self.root)))
        file.write_text("package com.tntmux.other\nclass TerminalGlScene\n")
        self.assertEqual(2, len(policy.check(self.root)))

    def test_legacy_packages_stay_owned_until_their_allowance_is_removed(self):
        self.module(":termlib", "org.connectbot.terminal")
        for project in (":terminal:api", ":terminal:gl", ":terminal:termlib"):
            self.module(project)
        errors = policy.check(self.root)
        self.assertEqual(3, len(errors))
        for project in (":terminal:api", ":terminal:gl", ":terminal:termlib"):
            package = policy.expected_namespace(project)
            self.assertIn(
                f"module namespaces overlap: {project} ({package}) and :termlib ({package})",
                errors,
            )
        with patch.dict(policy.LEGACY_FILES, clear=True):
            self.assertEqual([], policy.check(self.root))

    def test_legacy_exception_does_not_apply_in_other_modules_or_source_sets(
        self,
    ):
        directory = self.module(":termlib", "org.connectbot.terminal")
        self.source(
            directory, "com.tntmux.terminal.gl", "test", name="TerminalGlScene"
        )
        other = self.module(":feature:desktop")
        self.source(other, "com.tntmux.terminal.gl", name="TerminalGlScene")
        self.assertEqual(2, len(policy.check(self.root)))

    def test_legacy_test_files_are_accepted_only_in_their_own_source_set(self):
        directory = self.module(":termlib", "org.connectbot.terminal")
        self.source(
            directory,
            "com.tntmux.terminal.gl",
            "test",
            name="TerminalGlSceneTest",
        )
        self.assertEqual([], policy.check(self.root))
        self.source(
            directory, "com.tntmux.terminal.gl", name="TerminalGlSceneTest"
        )
        self.assertEqual(1, len(policy.check(self.root)))

    def test_missing_namespace_and_missing_package_fail_closed(self):
        directory = self.module(":core:workspace")
        (directory / "build.gradle.kts").write_text(
            'plugins { id("com.android.library") }\n'
        )
        self.assertIn("missing Android namespace", policy.check(self.root)[0])
        (directory / "build.gradle.kts").write_text(
            '// id("org.jetbrains.kotlin.jvm")\n'
        )
        self.assertIn("missing Android namespace", policy.check(self.root)[0])
        (directory / "build.gradle.kts").write_text(
            'android { namespace = "com.tntmux.core.workspace" }\n'
        )
        file = self.source(directory, "com.tntmux.core.workspace")
        file.write_text("// package com.tntmux.core.workspace\nclass Record\n")
        self.assertIn("<missing>", policy.check(self.root)[0])

    def test_comments_cannot_supply_includes_namespace_or_a_package(self):
        directory = self.module(":feature:desktop")
        settings = self.root / "android/settings.gradle.kts"
        settings.write_text('// include(":bogus")\n' + settings.read_text())
        self.assertEqual([":feature:desktop"], policy.modules(self.root))
        build = directory / "build.gradle.kts"
        build.write_text(
            '// namespace = "com.tntmux.bogus"\n' + build.read_text()
        )
        self.assertEqual([], policy.check(self.root))

    def test_only_real_package_headers_count(self):
        self.assertEqual(
            "com.tntmux.real",
            policy.source_package(
                '/*\npackage com.tntmux.fake\n*/\n@file:Name("header")\npackage com.tntmux.real\n'
            ),
        )
        self.assertEqual(
            "",
            policy.source_package(
                'val text = """\npackage com.tntmux.fake\n"""\n'
            ),
        )
        # Body literals need not be parsed to read a legitimate header.
        self.assertEqual(
            "com.tntmux.real",
            policy.source_package(
                'package com.tntmux.real\nval text = "body"\n'
            ),
        )

    def test_dynamic_includes_directory_overrides_and_namespaces_fail_closed(
        self,
    ):
        directory = self.module(":feature:desktop")
        settings = self.root / "android/settings.gradle.kts"
        for text in [
            "include(projectName)\n",
            'includeFlat("desktop")\n',
            'include(":feature:desktop")\nproject(":feature:desktop").projectDir = file("elsewhere")\n',
        ]:
            settings.write_text(text)
            with self.subTest(text=text), self.assertRaises(ValueError):
                policy.check(self.root)
        settings.write_text('include(":feature:desktop")\n')
        for value in [
            "namespaceValue",
            '"com.tntmux.feature.desktop" + suffix',
        ]:
            (directory / "build.gradle.kts").write_text(
                "android { namespace = " + value + " }\n"
            )
            self.assertIn(
                "namespace must be a literal", policy.check(self.root)[0]
            )


if __name__ == "__main__":
    unittest.main()
