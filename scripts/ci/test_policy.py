from pathlib import Path
import tempfile
import subprocess
import unittest
from unittest.mock import patch
import zipfile

import policy

APK_ABIS = ("arm64-v8a", "x86_64")
APK_JNI_LIBRARIES = (
    "libtntmux_ffi.so",
    "libjni_cb_term.so",
    "libjnidispatch.so",
    "libtntmux_gl.so",
)


class CoveragePolicyTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        (self.root / "scripts/ci").mkdir(parents=True)
        (self.root / "android/app").mkdir(parents=True)
        self.app = self.root / "android/app/build.gradle.kts"
        self.app.write_text('plugins { id("tntmux.android-application") }\n')
        self.catalog = self.root / policy.CATALOG
        self.catalog.parent.mkdir(parents=True)
        self.catalog.write_text(
            '[versions]\njacoco = "0.8.15"\n'
            "[libraries]\n"
            'jacoco-agent = { module = "org.jacoco:org.jacoco.agent", version.ref = "jacoco" }\n'
            'jacoco-ant = { module = "org.jacoco:org.jacoco.ant", version.ref = "jacoco" }\n'
        )
        self.convention = self.root / policy.COVERAGE_PLUGIN
        self.convention.parent.mkdir(parents=True)
        self.module_conventions = self.convention.with_name(
            "ModuleConventions.java"
        )
        self.module_conventions.write_text(
            "project.getDependencyLocking().lockAllConfigurations();\n"
        )
        for name in (
            "AndroidApplicationPlugin",
            "AndroidLibraryPlugin",
            "AndroidTestPlugin",
            "JvmLibraryPlugin",
        ):
            self.convention.with_name(name + ".java").write_text(
                "ModuleConventions.configure(project);\n"
            )
        self.convention.with_name("FeaturePlugin.java").write_text(
            'project.getPluginManager().apply("tntmux.android-library");\n'
        )
        self.convention.write_text("""
String jacocoVersion = ModuleConventions.version(project, "jacoco");
gradle.setToolVersion(jacocoVersion);
extension.getTestCoverage().setJacocoVersion(jacocoVersion);
project.getDependencies().add("jacocoAgent", ModuleConventions.library(project, "jacoco-agent"));
project.getDependencies().add("jacocoAnt", ModuleConventions.library(project, "jacoco-ant"));
extension.getBuildTypes().create("coverage", coverage -> {
    coverage.setEnableUnitTestCoverage(true);
    if (application) {
        coverage.setEnableAndroidTestCoverage(true);
    }
});
""")
        self.lock = self.root / "android/app/gradle.lockfile"
        self.lock.write_text(
            "org.jacoco:org.jacoco.agent:0.8.15=coverageRuntimeClasspath\n"
        )
        self.robolectric = self.root / policy.ROBOLECTRIC_PLUGIN
        self.robolectric.write_text("""
test.systemProperty("robolectric.offline", "true");
task.from(sdk);
test.getJvmArgumentProviders().add(sdkPath);
jacoco.setIncludeNoLocationClasses(true);
jacoco.setIncludes(List.of("com.tntmux.*"));
plugins.withPlugin("tntmux.jvm-library", plugin -> {
    configureJvmClasspaths(project);
    configureTests(project, options, "test");
});
""")
        subprocess.run(["git", "add", "android"], cwd=self.root, check=True)

    def test_new_android_projects_require_tracked_locks(self):
        build = self.root / "android/feature/hosts"
        build.mkdir(parents=True)
        (build / "build.gradle.kts").touch()
        with self.assertRaisesRegex(
            ValueError, "needs a committed Gradle lockfile"
        ):
            policy.check(self.root)
        lock = build / "gradle.lockfile"
        lock.touch()
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        policy.check(self.root)

    def test_pinned_and_isolated(self):
        policy.check(self.root)

    def setup_dependency_analysis(self):
        shared = self.root / policy.DEPENDENCY_ANALYSIS_POLICY
        fatal = """dependencyAnalysis { issues { all {
    onUnusedDependencies { severity('fail') }
    onIncorrectConfiguration {
        severity('fail')
        exclude(':ffi')
    }
    onUsedTransitiveDependencies { severity('fail') }
} } }
"""
        shared.write_text(fatal)
        fixture = self.root / policy.DEPENDENCY_ANALYSIS_FIXTURE
        fixture.parent.mkdir(parents=True)
        root_build = self.root / "android/build.gradle.kts"
        for script, directory in (
            (root_build, "gradle"),
            (fixture, "../../../../../gradle"),
        ):
            script.write_text(
                f'apply(from = "{directory}/dependency-analysis-policy.gradle")\n'
                f'apply(from = "{directory}/compile-only-dependencies.gradle")\n'
            )
        for script in (root_build, fixture):
            script.with_name("gradle.lockfile").touch()
        self.catalog.write_text(
            self.catalog.read_text().replace(
                "[versions]\n", '[versions]\ndependency-analysis = "3.20.4"\n'
            )
        )
        subprocess.run(["git", "add", "android"], cwd=self.root, check=True)
        return shared, root_build, fixture

    def test_dependency_analysis_shares_fatal_rules_in_production_and_in_the_fixture(
        self,
    ):
        shared, root_build, fixture = self.setup_dependency_analysis()
        policy.check_dependency_analysis_policy(self.root, ())

        for caller in (root_build, fixture):
            with self.subTest(caller=caller.relative_to(self.root)):
                statement = caller.read_text()
                for line in statement.splitlines():
                    caller.write_text(statement.replace(line, f"// {line}"))
                    with self.assertRaisesRegex(
                        ValueError,
                        "must apply the shared dependency analysis policy",
                    ):
                        policy.check_dependency_analysis_policy(self.root, ())
                caller.write_text(statement)
        for handler in (
            "onAny",
            "onUnusedDependencies",
            "onIncorrectConfiguration",
            "onUsedTransitiveDependencies",
        ):
            with self.subTest(handler=handler):
                self.app.write_text(f"{handler} {{ severity('warn') }}\n")
                with self.assertRaisesRegex(
                    ValueError, "in the shared policy only"
                ):
                    policy.check_dependency_analysis_policy(
                        self.root, ("android/app/build.gradle.kts",)
                    )
        original = shared.read_text()
        for before, after in (
            (
                "onUnusedDependencies { severity('fail')",
                "onUnusedDependencies { severity('warn')",
            ),
            (
                "onIncorrectConfiguration {\n        severity('fail')",
                "onIncorrectConfiguration {\n        severity('warn')",
            ),
            (
                "onUsedTransitiveDependencies { severity('fail')",
                "onUsedTransitiveDependencies { severity('warn')",
            ),
            ("exclude(':ffi')", "exclude(':core:model')"),
        ):
            with self.subTest(before=before):
                shared.write_text(original.replace(before, after))
                with self.assertRaisesRegex(
                    ValueError,
                    "must fail on unused, incorrectly scoped, and undeclared",
                ):
                    policy.check_dependency_analysis_policy(self.root, ())

    def test_test_fixture_sources_require_an_enabled_fixture_set_and_no_junit_test(
        self,
    ):
        directory = self.root / "android/core/data"
        source = directory / "src/testFixtures/kotlin/Sample.kt"
        source.parent.mkdir(parents=True)
        build = directory / "build.gradle.kts"
        (directory / "gradle.lockfile").touch()
        library = 'plugins { id("tntmux.android-library") }\n'
        build.write_text(library + "// testFixtures.enable = true\n")
        source.write_text('class Helper { val example = "@Test" }\n')
        subprocess.run(
            ["git", "add", "android/core/data"], cwd=self.root, check=True
        )
        with self.assertRaisesRegex(
            ValueError, "src/testFixtures/kotlin/Sample.kt"
        ):
            policy.check(self.root)
        build.write_text(library + "android { testFixtures.enable = true }\n")
        source.write_text(
            "import org.junit.Before\nimport org.junit.Assert.assertTrue\n"
            "// @Theory and @[Test] are executable test annotations.\n"
            "class Helper {\n"
            "    @Before fun initialize() = assertTrue(true)\n"
            '    val example = "@[Test]"\n'
            "}\n"
        )
        policy.check(self.root)

        for test in (
            "@Test",
            "@org.junit.Test",
            "@org.junit . Test",
            "import org.junit.Test as Case\n@Case",
            "import org . junit . Test as `run case`\n@`run case`",
            "@[Test]",
            '@[Suppress("unused") org.junit.Test]',
            "typealias Case = org.junit.Test\n@Case",
            "import org.junit.Test as Marker\ntypealias Case = Marker\n"
            "private typealias MyCase = Case\n@[MyCase]",
            "import org.junit.experimental.theories.Theory\n@Theory",
            "import org.junit.experimental.theories.Theory as Example\n@[Example]",
        ):
            with self.subTest(test=test):
                source.write_text(
                    test + '\nfun wouldNeverRun() = error("unrun")\n'
                )
                with self.assertRaisesRegex(
                    ValueError, "src/testFixtures/kotlin/Sample.kt"
                ):
                    policy.check(self.root)

        (source.parent / "Cases.kt").write_text(
            "package sample\nimport org.junit.Test as Marker\ntypealias Case = Marker\n"
        )
        for annotation in (
            "package sample\n@Case",
            "package sample\n@sample.Case",
            "package other\nimport sample.Case as Spec\n@[Spec]",
            "package other\nimport sample.*\n@Case",
        ):
            with self.subTest(annotation=annotation):
                source.write_text(annotation + "\nfun wouldNeverRun() = Unit\n")
                with self.assertRaisesRegex(
                    ValueError, "src/testFixtures/kotlin/Sample.kt"
                ):
                    policy.check(self.root)

    def test_shared_fixture_main_sources_have_no_junit_tests(self):
        directory = self.root / "android/core/testing"
        source = directory / "src/main/kotlin/Fixture.kt"
        source.parent.mkdir(parents=True)
        (directory / "build.gradle.kts").write_text(
            'plugins { id("tntmux.android-library") }\n'
        )
        (directory / "gradle.lockfile").touch()
        source.write_text('class Fixture { val example = "@Test" }\n')
        subprocess.run(
            ["git", "add", "android/core/testing"], cwd=self.root, check=True
        )
        policy.check(self.root)

        example = (
            "class FixtureTest { @[org.junit.Test] fun example() = Unit }\n"
        )
        source.write_text(example)
        with self.assertRaisesRegex(
            ValueError, "core/testing/src/main/kotlin/Fixture.kt"
        ):
            policy.check(self.root)

        host_test = directory / "src/test/kotlin/FixtureTest.kt"
        host_test.parent.mkdir(parents=True)
        source.rename(host_test)
        with self.assertRaisesRegex(
            ValueError, "core/testing/src/test/kotlin/FixtureTest.kt"
        ):
            policy.check(self.root)

    def test_owned_test_and_theory_annotations_are_not_junit_cases(self):
        module = self.root / "android/core/data"
        source = module / "src/testFixtures/kotlin/Fixture.kt"
        source.parent.mkdir(parents=True)
        (module / "build.gradle.kts").write_text(
            'plugins { id("tntmux.android-library") }\nandroid { testFixtures.enable = true }\n'
        )
        (module / "gradle.lockfile").touch()
        declarations = module / "src/main/kotlin/Annotations.kt"
        declarations.parent.mkdir(parents=True)
        declarations.write_text(
            "package markers\nannotation class Test\nannotation class Theory\n"
        )
        subprocess.run(
            ["git", "add", "android/core/data"], cwd=self.root, check=True
        )

        for header in (
            "package markers\nimport org.junit.*",
            "package helpers\nimport markers.*",
        ):
            with self.subTest(header=header):
                source.write_text(
                    header + "\n@Test @Theory fun helper() = Unit\n"
                )
                policy.check(self.root)

        source.write_text(
            "package markers\nimport org.junit.Test\n@Test fun hiddenCase() = Unit\n"
        )
        with self.assertRaisesRegex(
            ValueError, "src/testFixtures/kotlin/Fixture.kt"
        ):
            policy.check(self.root)

        for marker in (
            "private annotation class Test",
            "private typealias Test = ProjectMarker",
        ):
            with self.subTest(marker=marker):
                declarations.write_text(
                    f"package markers\nannotation class ProjectMarker\n{marker}\n"
                )
                source.write_text(
                    "package markers\nimport org.junit.*\n@Test fun hiddenCase() = Unit\n"
                )
                with self.assertRaisesRegex(
                    ValueError, "src/testFixtures/kotlin/Fixture.kt"
                ):
                    policy.check(self.root)
                source.write_text(
                    f"package markers\nimport org.junit.*\n{marker}\n@Test fun helper() = Unit\n"
                )
                policy.check(self.root)

    def test_java_test_fixtures_plugin_shorthand_enables_fixture_sources(self):
        module = self.root / "android/core/input"
        source = module / "src/testFixtures/kotlin/Fixture.kt"
        source.parent.mkdir(parents=True)
        source.write_text("class Fixture\n")
        script = module / "build.gradle.kts"
        (module / "gradle.lockfile").touch()
        subprocess.run(
            ["git", "add", "android/core/input"], cwd=self.root, check=True
        )
        for declaration in ("`java-test-fixtures`", 'id("java-test-fixtures")'):
            with self.subTest(declaration=declaration):
                script.write_text(
                    f'plugins {{ id("tntmux.jvm-library"); {declaration} }}\n'
                )
                policy.check(self.root)
                script.write_text(
                    f'plugins {{ id("tntmux.jvm-library"); {declaration} apply false }}\n'
                )
                with self.assertRaisesRegex(
                    ValueError, "src/testFixtures/kotlin/Fixture.kt"
                ):
                    policy.check(self.root)

    def register_suites(self, conventions):
        android = self.root / "android"
        for module, plugins in conventions.items():
            directory = android / module[1:].replace(":", "/")
            directory.mkdir(parents=True, exist_ok=True)
            (directory / "gradle.lockfile").touch()
            (directory / "build.gradle.kts").write_text(
                "plugins { "
                + "; ".join(f'id("{plugin}")' for plugin in plugins)
                + " }\n"
            )
        includes = ", ".join(f'"{module}"' for module in (":app", *conventions))
        (android / "settings.gradle.kts").write_text(f"include({includes})\n")
        (android / "build.gradle.kts").write_text(
            'val androidCoverageConventions = setOf("tntmux.android-application", "tntmux.feature", "tntmux.coverage")\n'
        )
        (android / "gradle.lockfile").touch()
        subprocess.run(["git", "add", "android"], cwd=self.root, check=True)

    def test_host_test_sources_require_a_module_in_the_coverage_suite(self):
        self.register_suites(
            {
                ":ffi": ("tntmux.android-library",),
                ":termlib": ("tntmux.android-library",),
                ":core:testing": ("tntmux.android-library",),
                ":core:input": ("tntmux.jvm-library",),
                ":core:data": ("tntmux.android-library", "tntmux.coverage"),
                ":feature:hosts": ("tntmux.feature",),
            }
        )
        for module in (
            "app",
            "core/input",
            "core/data",
            "feature/hosts",
            "ffi",
            "termlib",
            "core/testing",
        ):
            with self.subTest(module=module):
                source = (
                    self.root
                    / f"android/{module}/src/test/kotlin/FixtureTest.kt"
                )
                source.parent.mkdir(parents=True)
                source.write_text(
                    "class FixtureTest { @org.junit.Test fun example() = Unit }\n"
                )
                if module in {"ffi", "termlib", "core/testing"}:
                    with self.assertRaisesRegex(
                        ValueError, str(source.relative_to(self.root))
                    ):
                        policy.check(self.root)
                    source.unlink()
                else:
                    policy.check(self.root)

    def test_device_test_sources_require_both_compilation_and_a_device_suite(
        self,
    ):
        self.register_suites(
            {
                ":core:keyvault": ("tntmux.android-library", "tntmux.coverage"),
                ":feature:hosts": ("tntmux.feature",),
            }
        )
        scripts = self.root / "scripts/android"
        scripts.mkdir(parents=True)
        compile_script = scripts / "run-coverage.sh"
        compile_script.write_text(
            "gradle :app:compileCoverageAndroidTestKotlin :core:keyvault:compileCoverageAndroidTestKotlin\n"
            "gradle :feature:hosts:compileCoverageAndroidTestKotlin\n"
        )
        device_script = scripts / "run-device-tests.sh"
        device_script.write_text(
            "gradle :app:assembleDebugAndroidTest :core:keyvault:assembleDebugAndroidTest"
            " :feature:hosts:assembleDebugAndroidTest\n"
            'TEST_APK="$ROOT/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"\n'
            'KEYSTORE_APK="$ROOT/android/core/keyvault/build/outputs/apk/androidTest/debug/keyvault-debug-androidTest.apk"\n'
            'UNUSED_APK="$ROOT/android/feature/hosts/build/outputs/apk/androidTest/debug/hosts-debug-androidTest.apk"\n'
            'install_apk com.tntmux.test "$TEST_APK"\n'
            'install_apk com.tntmux.core.keyvault.test "$KEYSTORE_APK"\n'
            '# install_apk com.tntmux.feature.hosts.test "$UNUSED_APK"\n'
        )

        for module in ("app", "core/keyvault", "feature/hosts"):
            with self.subTest(module=module):
                source = (
                    self.root
                    / f"android/{module}/src/androidTest/kotlin/FixtureTest.kt"
                )
                source.parent.mkdir(parents=True)
                source.write_text(
                    "class FixtureTest { @org.junit.Test fun example() = Unit }\n"
                )
                if module == "feature/hosts":
                    with self.assertRaisesRegex(
                        ValueError, str(source.relative_to(self.root))
                    ):
                        policy.check(self.root)
                    source.unlink()
                else:
                    policy.check(self.root)

        compile_script.write_text(
            "gradle :app:compileCoverageAndroidTestKotlin\n"
        )
        with self.assertRaisesRegex(
            ValueError, "core/keyvault/src/androidTest/kotlin/FixtureTest.kt"
        ):
            policy.check(self.root)

    def test_jvm_module_has_no_android_test_source_set(self):
        directory = self.root / "android/core/input"
        source = directory / "src/androidTest/kotlin/Sample.kt"
        source.parent.mkdir(parents=True)
        (directory / "build.gradle.kts").write_text(
            'plugins { id("tntmux.jvm-library") }\n'
        )
        (directory / "gradle.lockfile").touch()
        source.write_text(
            '@org.junit.Test fun wouldNeverRun() = error("unrun")\n'
        )
        subprocess.run(
            ["git", "add", "android/core/input"], cwd=self.root, check=True
        )
        with self.assertRaisesRegex(
            ValueError, "src/androidTest/kotlin/Sample.kt"
        ):
            policy.check(self.root)

    def test_conventions_must_enable_module_locking(self):
        self.module_conventions.write_text(
            "// project.getDependencyLocking().lockAllConfigurations();\n"
        )
        with self.assertRaisesRegex(
            ValueError, "ModuleConventions.java.*lockAllConfigurations"
        ):
            policy.check(self.root)

    def test_each_module_convention_calls_the_locking_hook(self):
        for name in (
            "AndroidApplicationPlugin",
            "AndroidLibraryPlugin",
            "AndroidTestPlugin",
            "JvmLibraryPlugin",
            "FeaturePlugin",
        ):
            with self.subTest(convention=name):
                plugin = self.convention.with_name(name + ".java")
                original = plugin.read_text()
                plugin.write_text("// " + original)
                with self.assertRaisesRegex(ValueError, name + r"\.java.*lock"):
                    policy.check(self.root)
                plugin.write_text(original)

    def test_application_must_apply_its_convention(self):
        for declaration in (
            '// id("tntmux.android-application")',
            'id("tntmux.android-application") apply false',
            'id("tntmux.android-application").apply(false)',
        ):
            with self.subTest(declaration=declaration):
                self.app.write_text("plugins {\n    " + declaration + "\n}\n")
                with self.assertRaisesRegex(
                    ValueError, "application must use its build convention"
                ):
                    policy.check(self.root)

    def test_version_catalog_must_be_committed(self):
        subprocess.run(
            ["git", "rm", "--cached", str(self.catalog)],
            cwd=self.root,
            check=True,
            stdout=subprocess.DEVNULL,
        )
        with self.assertRaisesRegex(
            ValueError, "commit Gradle's pinned version catalog"
        ):
            policy.check(self.root)

    def test_jacoco_requires_one_exact_release(self):
        for version in ("0.8", "0.8.15-rc1"):
            with self.subTest(version=version):
                self.catalog.write_text(f'[versions]\njacoco = "{version}"\n')
                self.lock.write_text(
                    f"org.jacoco:org.jacoco.agent:{version}=coverageRuntimeClasspath\n"
                )
                with self.assertRaisesRegex(
                    ValueError, "one exact JaCoCo release pin"
                ):
                    policy.check(self.root)

    def test_agp_and_the_agent_share_one_exact_pin(self):
        original = self.convention.read_text()
        for statement in (
            'String jacocoVersion = ModuleConventions.version(project, "jacoco");',
            "gradle.setToolVersion(jacocoVersion);",
            "extension.getTestCoverage().setJacocoVersion(jacocoVersion);",
            'project.getDependencies().add("jacocoAgent", ModuleConventions.library(project, "jacoco-agent"));',
            'project.getDependencies().add("jacocoAnt", ModuleConventions.library(project, "jacoco-ant"));',
        ):
            with self.subTest(statement=statement):
                self.convention.write_text(
                    original.replace(statement, "// " + statement)
                )
                with self.assertRaisesRegex(
                    ValueError, "read JaCoCo's exact version from the catalog"
                ):
                    policy.check(self.root)

    def test_pin_update_without_coverage_graph_cannot_remove_runtime_agent(
        self,
    ):
        for entry in ("", "org.jacoco:org.jacoco.agent:0.8.15=jacocoAgent\n"):
            with self.subTest(entry=entry):
                self.lock.write_text(entry)
                with self.assertRaisesRegex(
                    ValueError, "coverage runtime agent missing"
                ):
                    policy.check(self.root)

    def test_floating_or_different_pin(self):
        for version in ("latest", "0.8.+", "[0.8,0.9)", "0.8.14"):
            with self.subTest(version=version):
                self.catalog.write_text(f'[versions]\njacoco = "{version}"\n')
                with self.assertRaises(ValueError):
                    policy.check(self.root)

    def test_jacoco_lock_uses_the_reviewed_version(self):
        with self.lock.open("a") as stream:
            stream.write("org.jacoco:org.jacoco.agent:0.8.14=jacocoAgent\n")
        with self.assertRaisesRegex(
            ValueError, "unreviewed JaCoCo version in lockfile"
        ):
            policy.check(self.root)

    def test_jacoco_lock_keeps_the_agent_out_of_shipping_configurations(self):
        self.lock.write_text(
            "org.jacoco:org.jacoco.agent:0.8.15=coverageRuntimeClasspath,debugRuntimeClasspath\n"
        )
        with self.assertRaisesRegex(
            ValueError, "JaCoCo leaked into shipping configuration"
        ):
            policy.check(self.root)

    def test_kotlin_declarations_keep_test_runtime_aliases_out_of_shipping_variants(
        self,
    ):
        with self.catalog.open("a") as catalog:
            catalog.write(
                'jacoco-core = { module = "org.jacoco:org.jacoco.core", version.ref = "jacoco" }\n'
                'robolectric = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
                'test_sandbox = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
            )
        original = self.app.read_text()
        for declaration in (
            "implementation(libs.jacoco.core)",
            "implementation(libs.robolectric)",
            "debugImplementation(libs.robolectric)",
            "releaseRuntimeOnly(libs.test.sandbox)",
            "coverageImplementation(libs.test.sandbox)",
            'add("debugImplementation", libs.test.sandbox)',
            "api(platform(libs.test.sandbox))",
        ):
            with self.subTest(declaration=declaration):
                self.app.write_text(
                    original + "dependencies { " + declaration + " }\n"
                )
                with self.assertRaisesRegex(
                    ValueError, "forbidden in production dependencies"
                ):
                    policy.check(self.root)

    def test_kotlin_external_declarations_use_catalog_pins(self):
        original = self.app.read_text()
        for notation in (
            "[1.0,2.0)",
            "1.0-SNAPSHOT",
            "latest.release",
            "1.+",
            "1.0",
        ):
            with self.subTest(version=notation):
                self.app.write_text(
                    original
                    + f'dependencies {{ implementation("example:library:{notation}") }}\n'
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "use the pinned Gradle catalog.*app/build.gradle.kts",
                ):
                    policy.check(self.root)

    def test_a_catalog_dependency_can_disable_transitives_without_overriding_its_pin(
        self,
    ):
        self.catalog.write_text(
            self.catalog.read_text().replace(
                "[versions]\n", '[versions]\njunit = "4.13.2"\n'
            )
            + 'junit = { module = "junit:junit", version.ref = "junit" }\n'
        )
        original = self.app.read_text()
        self.app.write_text(
            original
            + "dependencies { compileOnlyApi(libs.junit) { isTransitive = false } }\n"
        )
        policy.check(self.root)
        self.app.write_text(
            original + "dependencies { compileOnlyApi(libs.junit) {\n"
            '    isTransitive = false\n    version { strictly("4.0.0") }\n} }\n'
        )
        with self.assertRaisesRegex(
            ValueError, "use the pinned Gradle catalog.*app/build.gradle.kts"
        ):
            policy.check(self.root)

    def test_kotlin_dependencies_reject_unknown_notation(self):
        original = self.app.read_text()
        for declaration in (
            'testImplementation(group = "junit", name = "junit", version = "4.+")',
            'add("testImplementation", mapOf("group" to "junit", "name" to "junit", "version" to "4.+"))',
            'testImplementation("junit" + ":junit:" + version)',
            'constraints { implementation("junit", "junit", "4.+") }',
            "testImplementation(unknownProvider)",
        ):
            with self.subTest(declaration=declaration):
                self.app.write_text(
                    original + f"dependencies {{ {declaration} }}\n"
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "use the pinned Gradle catalog.*app/build.gradle.kts",
                ):
                    policy.check(self.root)

    def test_kotlin_dependency_declarations_accept_formatter_trailing_commas(
        self,
    ):
        original = self.app.read_text()
        self.app.write_text(
            original
            + """
dependencies {
    implementation(
        project(":core:model",),
    )
}
"""
        )
        policy.check(self.root)
        self.app.write_text(
            self.app.read_text().replace(
                'project(":core:model",)', 'project(":core:model", dynamic)'
            )
        )
        with self.assertRaisesRegex(
            ValueError, "use the pinned Gradle catalog.*app/build.gradle.kts"
        ):
            policy.check(self.root)

    def test_declaration_checks_fail_closed_on_unsupported_syntax(self):
        original = self.app.read_text()
        for declaration, diagnostic in (
            ("val handler = dependencies", "inline dependency declarations"),
            (
                'dependencies { val selected = project(":core:model") }',
                "inline dependency declarations",
            ),
            (
                'dependencies { add(configuration, project(":core:model")) }',
                "inline dependency declarations",
            ),
            (
                'dependencies { implementation(project(":core:model"))',
                "unclosed Gradle dependency declaration",
            ),
        ):
            with self.subTest(declaration=declaration):
                self.app.write_text(original + declaration + "\n")
                with self.assertRaisesRegex(ValueError, diagnostic):
                    policy.check(self.root)

    def test_kotlin_maven_literals_outside_dependency_blocks_are_rejected(self):
        original = self.app.read_text()
        for coordinate in (
            '"junit:junit"',
            '"junit:junit:4.+"',
            '"$junitGroup:junit:[4.0,5.0)"',
            '"${junitGroup}:junit:4.14-SNAPSHOT"',
            r'"junit\u003ajunit\u003a4.+"',
        ):
            with self.subTest(coordinate=coordinate):
                self.app.write_text(
                    original
                    + f'val junitGroup = "junit"\nval coordinate = {coordinate}\n'
                )
                with self.assertRaisesRegex(
                    ValueError, "pinned Gradle catalog for Maven coordinates"
                ):
                    policy.check(self.root)

    def test_kotlin_dependency_handler_escape_is_rejected(self):
        original = self.app.read_text()
        for declaration in (
            'getDependencies().add("testImplementation", "$junitGroup:junit:[4.0,5.0)")',
            'configurations.named("testImplementation") { withDependencies { add(computed) } }',
            'configurations.named("implementation") { defaultDependencies { add(computed) } }',
        ):
            with self.subTest(declaration=declaration):
                self.app.write_text(original + declaration + "\n")
                with self.assertRaisesRegex(
                    ValueError, "catalog.*declarations"
                ):
                    policy.check(self.root)

    def test_gradle_resolution_rules_cannot_override_catalog_pins(self):
        original = self.app.read_text()
        for rule in (
            'configurations.configureEach { resolutionStrategy.eachDependency { useVersion("4.+") } }',
            'configurations.configureEach { resolutionStrategy.force("junit" + ":junit:4.+") }',
            "configurations.configureEach { resolutionStrategy.dependencySubstitution { substitute(from).using(to) } }",
            "details.useVersion(version)",
            "details.useTarget(target)",
            "strategy.force(selected)",
            "strategy.eachDependency(selectVersion)",
            "strategy.dependencySubstitution(substitutions)",
        ):
            with self.subTest(rule=rule):
                self.app.write_text(original + rule + "\n")
                with self.assertRaisesRegex(
                    ValueError,
                    "Gradle resolution overrides bypass the pinned catalog",
                ):
                    policy.check(self.root)

    def test_component_metadata_rules_cannot_override_catalog_pins(self):
        (self.root / policy.ANDROID_SETTINGS).write_text('include(":app")\n')
        for name, rule in (
            (
                policy.ANDROID_SETTINGS,
                "dependencyResolutionManagement { components { all { allVariants { "
                'withDependencyConstraints { add("androidx.core" + ":core:" + "1.+") } } } } }',
            ),
            (
                "android/build-logic/settings.gradle.kts",
                "dependencyResolutionManagement { val rules = components; rules.all(rule) }",
            ),
            ("android/app/build.gradle.kts", "`components` { all(rule) }"),
            (
                f"{policy.BUILD_LOGIC}/SettingsPlugin.java",
                "settings.getDependencyResolutionManagement().getComponents().all(rule);",
            ),
            (
                f"{policy.BUILD_LOGIC}/SettingsPlugin.java",
                "variant.withDependencyConstraints(rule);",
            ),
        ):
            with self.subTest(name=name, rule=rule):
                path = self.root / name
                original = path.read_text() if path.is_file() else ""
                path.write_text(original + rule + "\n")
                try:
                    with self.assertRaisesRegex(
                        ValueError,
                        "Gradle component metadata rules bypass the pinned catalog",
                    ):
                        policy.check(self.root)
                finally:
                    path.write_text(original)

    def test_gradle_plugins_take_versions_from_catalog_aliases(self):
        original = self.app.read_text()
        for plugin in (
            'id("example.plugin") version "2.+"',
            'id("example.plugin") version "latest.release"',
            'id("example.plugin").version(pinnedVersion)',
        ):
            with self.subTest(plugin=plugin):
                self.app.write_text(original + f"plugins {{ {plugin} }}\n")
                with self.assertRaisesRegex(
                    ValueError,
                    "use a pinned catalog alias for Gradle plugin versions",
                ):
                    policy.check(self.root)
        self.app.write_text(
            original + ' `plugins` { id("example.plugin") version "2.+" }\n'
        )
        with self.assertRaisesRegex(
            ValueError, "use a pinned catalog alias for Gradle plugin versions"
        ):
            policy.check(self.root)
        init_script = self.root / "scripts/ci/example.gradle"
        self.app.write_text(original)
        init_script.write_text(
            "plugins { id 'example.plugin' version '2.+' }\n"
        )
        with self.assertRaisesRegex(
            ValueError, "use a pinned catalog alias for Gradle plugin versions"
        ):
            policy.check(self.root)

    def test_settings_import_the_catalog_without_overrides(self):
        for name, relative_catalog, alias, floating in (
            (
                "android/build-logic/settings.gradle.kts",
                "../gradle/libs.versions.toml",
                "kotlin",
                "2.+",
            ),
            (
                policy.JVM_ROBOLECTRIC_SETTINGS,
                "../../../../../gradle/libs.versions.toml",
                "robolectric",
                "4.+",
            ),
        ):
            settings = self.root / name
            settings.parent.mkdir(parents=True, exist_ok=True)
            prefix = (
                "dependencyResolutionManagement {\n"
                '    versionCatalogs { create("libs") {\n'
                f'        from(files("{relative_catalog}"))\n'
            )
            suffix = "    } }\n}\n"
            settings.write_text(prefix + suffix)
            policy.check(self.root)
            for override in (
                f'version("{alias}", "{floating}")',
                'library("example", "junit", "junit").version("4.+")',
                'plugin("example", "example.plugin").version("latest.release")',
            ):
                with self.subTest(settings=name, override=override):
                    settings.write_text(
                        prefix + "        " + override + "\n" + suffix
                    )
                    with self.assertRaisesRegex(
                        ValueError,
                        "versionCatalogs must import the shared pinned Gradle catalog",
                    ):
                        policy.check(self.root)
            settings.write_text(
                prefix.replace(relative_catalog, "another.versions.toml")
                + suffix
            )
            with self.assertRaisesRegex(
                ValueError,
                "versionCatalogs must import the shared pinned Gradle catalog",
            ):
                policy.check(self.root)
            settings.write_text(prefix + suffix)

    def test_kotlin_jvm_plugin_redirect_preserves_the_requested_catalog_version(
        self,
    ):
        settings = self.root / "android/settings.gradle.kts"
        redirect = """pluginManagement {
    resolutionStrategy.eachPlugin {
        if (requested.id.id == "org.jetbrains.kotlin.jvm" && requested.version != null) {
            useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
        }
    }
}
include(":app")
"""
        settings.write_text(redirect)
        jvm_settings = self.root / policy.JVM_ROBOLECTRIC_SETTINGS
        jvm_settings.parent.mkdir(parents=True)
        jvm_settings.write_text(redirect)
        policy.check(self.root)
        settings.write_text(
            redirect.replace(
                'useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")',
                'useVersion("2.+")',
            )
        )
        with self.assertRaisesRegex(
            ValueError, "Gradle resolution overrides bypass the pinned catalog"
        ):
            policy.check(self.root)
        settings.write_text(redirect)
        other_settings = self.root / "android/build-logic/settings.gradle.kts"
        other_settings.write_text(redirect)
        with self.assertRaisesRegex(
            ValueError, "Gradle resolution overrides bypass the pinned catalog"
        ):
            policy.check(self.root)

    def test_jvm_fixture_aligns_only_its_reviewed_kotlin_classpath(self):
        script = f"{policy.JVM_ROBOLECTRIC_FIXTURE}/build.gradle.kts"
        alignment = policy.KOTLIN_FIXTURE_CLASSPATH
        policy.check_resolution_overrides(
            alignment, policy.code(alignment), script
        )
        changed = alignment.replace(
            "useVersion(kotlinVersion)", 'useVersion("2.+")'
        )
        for text, path in (
            (changed, script),
            (alignment, "android/app/build.gradle.kts"),
        ):
            with self.subTest(path=path):
                with self.assertRaisesRegex(
                    ValueError,
                    "Gradle resolution overrides bypass the pinned catalog",
                ):
                    policy.check_resolution_overrides(
                        text, policy.code(text), path
                    )

    def test_robolectric_lock_keeps_the_runtime_out_of_android_app_configurations(
        self,
    ):
        self.app.write_text(
            'plugins { id("tntmux.android-application"); id("tntmux.robolectric") }\n'
        )
        with self.lock.open("a") as stream:
            stream.write(
                "org.robolectric:robolectric:4.17=debugRuntimeClasspath\n"
            )
        with self.assertRaisesRegex(
            ValueError,
            "local UI runtime leaked outside non-shipping host tests",
        ):
            policy.check(self.root)

    def test_robolectric_lock_keeps_the_runtime_out_of_jvm_main_configurations(
        self,
    ):
        module = self.root / "android/core/input/build.gradle.kts"
        module.parent.mkdir(parents=True)
        module.write_text(
            'plugins { id("tntmux.jvm-library"); id("tntmux.robolectric") }\n'
        )
        lock = module.with_name("gradle.lockfile")
        lock.write_text(
            "org.robolectric:robolectric:4.17=runtimeClasspath,testRuntimeClasspath\n"
        )
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        with self.assertRaisesRegex(
            ValueError,
            "local UI runtime leaked.*android/core/input/gradle.lockfile",
        ):
            policy.check(self.root)

    def test_activity_manifest_lock_limits_the_manifest_to_host_tests(self):
        original = self.lock.read_text()
        for scope in ("releaseRuntimeClasspath", "coverageRuntimeClasspath"):
            with self.subTest(scope=scope):
                self.lock.write_text(
                    original
                    + f"androidx.compose.ui:ui-test-manifest:1.12.1={scope}\n"
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "test activity manifest leaked outside non-shipping host tests",
                ):
                    policy.check(self.root)

    def test_activity_manifest_is_shared_only_by_host_test_variants(self):
        with self.lock.open("a") as stream:
            stream.write(
                "androidx.compose.ui:ui-test-manifest:1.12.1="
                "debugUnitTestRuntimeClasspath,coverageUnitTestRuntimeClasspath,releaseUnitTestRuntimeClasspath\n"
            )
        policy.check(self.root)

    def test_local_ui_runtime_requires_offline_coverage_configuration(self):
        module = self.root / "android/programs"
        module.mkdir()
        lockfile = module / "gradle.lockfile"
        lockfile.touch()
        subprocess.run(["git", "add", str(lockfile)], cwd=self.root, check=True)
        with self.catalog.open("a") as catalog:
            catalog.write(
                'robolectric = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
                'sandbox = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
            )
        for alias in ("robolectric", "sandbox"):
            with self.subTest(alias=alias):
                (module / "build.gradle.kts").write_text(
                    'plugins { id("tntmux.android-library") }\n'
                    f"dependencies {{ testImplementation(libs.{alias}) }}\n"
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "requires verified offline SDKs.*android/programs",
                ):
                    policy.check(self.root)

    def test_transitive_robolectric_runtime_requires_the_offline_convention(
        self,
    ):
        with self.lock.open("a") as stream:
            stream.write(
                "org.robolectric:robolectric:4.17=debugUnitTestRuntimeClasspath\n"
            )
        with self.assertRaisesRegex(
            ValueError, "requires verified offline SDKs.*app/gradle.lockfile"
        ):
            policy.check(self.root)

    def test_robolectric_fixtures_resolve_only_for_compilation_and_lint(self):
        with self.catalog.open("a") as catalog:
            catalog.write(
                'sandbox = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
            )
        build = self.root / policy.TEST_FIXTURE_BUILD
        lock = self.root / policy.TEST_FIXTURE_LOCK
        build.parent.mkdir(parents=True)
        declaration = "dependencies { testFixturesCompileOnly(libs.sandbox) }\n"
        build.write_text(declaration)
        entry = "org.robolectric:robolectric:4.17=debugTestFixturesCompileClasspath,releaseTestFixturesLintChecksClasspath"
        lock.write_text(entry + ",analysisTestFixturesCompileClasspath\n")
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        policy.check(self.root)
        for invalid in (
            "analysisTestFixturesRuntimeClasspath",
            "debugTestFixturesRuntimeClasspath",
        ):
            with self.subTest(invalid=invalid):
                lock.write_text(entry + f",{invalid}\n")
                with self.assertRaisesRegex(
                    ValueError,
                    "Robolectric fixtures require testFixturesCompileOnly without runtime",
                ):
                    policy.check(self.root)
        lock.write_text(entry + "\n")
        build.write_text("// " + declaration)
        with self.assertRaisesRegex(
            ValueError, "Robolectric fixtures require testFixturesCompileOnly"
        ):
            policy.check(self.root)
        lock.write_text("")
        with self.lock.open("a") as stream:
            stream.write(entry + "\n")
        with self.assertRaisesRegex(
            ValueError,
            "local UI runtime leaked outside non-shipping host tests",
        ):
            policy.check(self.root)

    def test_robolectric_convention_configures_offline_sdk_and_sandbox_coverage(
        self,
    ):
        self.app.write_text(
            self.app.read_text().replace(
                'id("tntmux.android-application")',
                'id("tntmux.android-application"); id("tntmux.robolectric")',
            )
        )
        original = self.robolectric.read_text()
        policy.check(self.root)
        for setting in original.strip().splitlines()[:-1]:
            with self.subTest(setting=setting):
                self.robolectric.write_text(
                    original.replace(setting, "// " + setting)
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "requires verified offline SDKs and sandbox coverage",
                ):
                    policy.check(self.root)

    def test_jvm_robolectric_requires_the_offline_convention(self):
        module = self.root / "android/core/input/build.gradle.kts"
        module.parent.mkdir(parents=True)
        module.write_text(
            'plugins { id("tntmux.jvm-library"); id("tntmux.robolectric") }\n'
        )
        lock = module.with_name("gradle.lockfile")
        lock.write_text(
            "org.robolectric:robolectric:4.17=testCompileClasspath,testRuntimeClasspath\n"
        )
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        policy.check(self.root)
        module.write_text('plugins { id("tntmux.jvm-library") }\n')
        with self.assertRaisesRegex(
            ValueError, "requires verified offline SDKs"
        ):
            policy.check(self.root)

    def test_robolectric_requires_a_supported_module_convention(self):
        module = self.root / "android/core/data/build.gradle.kts"
        module.parent.mkdir(parents=True)
        module.write_text('plugins { id("tntmux.robolectric") }\n')
        lock = module.with_name("gradle.lockfile")
        lock.touch()
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        with self.assertRaisesRegex(
            ValueError, "tntmux.robolectric requires a module convention"
        ):
            policy.check(self.root)

    def test_coverage_plugin_must_configure_both_kinds_of_test(self):
        original = self.convention.read_text()
        for text in (
            original.replace("coverage.setEnableUnitTestCoverage(true);", ""),
            original.replace(
                "coverage.setEnableUnitTestCoverage",
                "debug.setEnableUnitTestCoverage",
            ),
            original.replace('create("coverage"', 'create("release"'),
        ):
            with self.subTest(text=text):
                self.convention.write_text(text)
                with self.assertRaisesRegex(ValueError, "isolated"):
                    policy.check(self.root)

    def test_gradle_catalog_dependencies_use_version_aliases(self):
        original = self.catalog.read_text()
        for invalid in (
            'example = "1.0-SNAPSHOT"',
            'example = { module = "test:library", version = "1.+" }',
            'example = { module = "test:library", "version" = "latest.release" }',
            'example = "test:library:latest.release"',
            '[libraries.example]\nmodule = "test:library"\nversion = "latest.release"',
            'example = { module = "test:library", version.ref = "absent" }',
        ):
            with self.subTest(entry=invalid):
                self.catalog.write_text(original + invalid + "\n")
                with self.assertRaisesRegex(ValueError, "Gradle catalog"):
                    policy.check(self.root)

    def test_gradle_catalog_plugins_use_version_aliases(self):
        original = self.catalog.read_text()
        for entry in (
            'example = { id = "example.plugin", version.ref = "jacoco" }',
            'example = { id = "example.plugin", version = "latest.release" }',
            'example = { id = "example.plugin", version = "1.0" }',
            'example = { id = "example.plugin" }',
            'example = "example.plugin:1.+"',
            'example = { id = "example.plugin", version.ref = "missing" }',
        ):
            with self.subTest(entry=entry):
                self.catalog.write_text(original + "[plugins]\n" + entry + "\n")
                if 'version.ref = "jacoco"' in entry:
                    policy.check(self.root)
                else:
                    with self.assertRaisesRegex(ValueError, "Gradle catalog"):
                        policy.check(self.root)

    def test_gradle_catalog_requires_distinct_tables_and_aliases(self):
        original = self.catalog.read_text()
        for text, diagnostic in (
            (
                original + "[versions]\n",
                "unrecognized or repeated Gradle catalog section",
            ),
            (
                original + "[bundles]\n",
                "unrecognized or repeated Gradle catalog section",
            ),
            (
                'orphan = "1.0"\n' + original,
                "declare the Gradle catalog section before its entries",
            ),
            (
                original
                + 'jacoco_agent = { module = "org.jacoco:org.jacoco.agent", version.ref = "jacoco" }\n',
                "Gradle catalog library accessors must be distinct",
            ),
        ):
            with self.subTest(diagnostic=diagnostic):
                self.catalog.write_text(text)
                with self.assertRaisesRegex(ValueError, diagnostic):
                    policy.check(self.root)

    def test_ordinary_catalog_version_aliases_must_be_exact(self):
        original = self.catalog.read_text()
        for value in (
            "4.+",
            "latest.release",
            "[4.0,5.0)",
            "4.14-SNAPSHOT",
            "4.13.2",
        ):
            with self.subTest(value=value):
                entry = f'junit = "{value}"\n'
                self.catalog.write_text(
                    original.replace("[libraries]", entry + "[libraries]")
                )
                if value == "4.13.2":
                    policy.check(self.root)
                else:
                    with self.assertRaisesRegex(
                        ValueError,
                        "distinct aliases with exact versions: junit",
                    ):
                        policy.check(self.root)

    def test_jacoco_artifacts_use_the_shared_catalog_version(self):
        original = self.catalog.read_text()
        self.catalog.write_text(
            original.replace(
                "[libraries]", 'other = "0.8.15"\n[libraries]'
            ).replace('version.ref = "jacoco"', 'version.ref = "other"', 1)
        )
        with self.assertRaisesRegex(
            ValueError, "JaCoCo libraries must use the shared JaCoCo pin"
        ):
            policy.check(self.root)

    def test_java_dependency_declarations_require_catalog_pins(self):
        source = self.convention.with_name("ExamplePlugin.java")
        for notation in (
            '"example:library:1.+"',
            '"example:library:latest.release"',
            '"example:library:1.0-SNAPSHOT"',
            '"example:library:[1.0,2.0)"',
            '"example:library"',
            '"example:library:1.0" + qualifier',
        ):
            with self.subTest(notation=notation):
                source.write_text(
                    f'project.getDependencies().add("testImplementation", {notation});\n'
                )
                with self.assertRaisesRegex(
                    ValueError, "use a Gradle catalog alias.*ExamplePlugin.java"
                ):
                    policy.check(self.root)
        with self.catalog.open("a") as catalog:
            catalog.write(
                'example = { module = "example:library", version.ref = "jacoco" }\n'
            )
        source.write_text(
            'project.getDependencies().add("testImplementation", '
            'ModuleConventions.library(project, "example"));\n'
        )
        policy.check(self.root)

    def test_java_dependency_handlers_must_use_inline_declarations(self):
        source = self.convention.with_name("ExamplePlugin.java")
        for declaration in (
            'DependencyHandler d = project.getDependencies(); d.add("implementation", "example:lib:1.+");',
            'project.getDependencies().create("example:lib:latest.release");',
            'var c = project.getDependencies().getConstraints(); c.add("implementation", "example:lib:1.+");',
        ):
            with self.subTest(declaration=declaration):
                source.write_text(declaration)
                with self.assertRaisesRegex(
                    ValueError,
                    "declare Gradle dependencies inline.*ExamplePlugin.java",
                ):
                    policy.check(self.root)

    def test_java_configuration_scope_must_be_literal(self):
        source = self.convention.with_name("ExamplePlugin.java")
        source.write_text(
            'project.getDependencies().add(scope, ModuleConventions.library(project, "jacoco-agent"));\n'
        )
        with self.assertRaisesRegex(
            ValueError,
            "use a literal dependency configuration.*ExamplePlugin.java",
        ):
            policy.check(self.root)

    def test_java_maven_literals_outside_dependency_handler_are_rejected(self):
        source = self.convention.with_name("ExamplePlugin.java")
        for coordinates in (
            "junit:junit",
            "junit:junit:4.+",
            "org.robolectric:robolectric:latest.release",
            r"junit\u003ajunit\u003a4.+",
        ):
            with self.subTest(coordinates=coordinates):
                source.write_text(f'String coordinate = "{coordinates}";\n')
                with self.assertRaisesRegex(
                    ValueError, "pinned Gradle catalog for Maven coordinates"
                ):
                    policy.check(self.root)

    def test_java_other_dependency_mutation_apis_are_rejected(self):
        source = self.convention.with_name("ExamplePlugin.java")
        for statement in (
            'project.getConfigurations().named("testImplementation", c -> c.withDependencies(d -> '
            'd.add(project.getDependencyFactory().create("junit:junit:4.+"))));',
            'project.getConfigurations().named("implementation", c -> c.defaultDependencies(d -> d.add(dynamic)));',
            "project.getDependencyFactory().create(dynamic);",
        ):
            with self.subTest(statement=statement):
                source.write_text(statement + "\n")
                with self.assertRaisesRegex(
                    ValueError, "catalog.*declarations"
                ):
                    policy.check(self.root)

    def test_java_build_logic_cannot_override_resolution(self):
        source = self.convention.with_name("JvmLibraryPlugin.java")
        original = source.read_text()
        for rule in (
            "project.getConfigurations().configureEach(c -> c.getResolutionStrategy().eachDependency("
            'd -> { if ("junit".equals(d.getRequested().getGroup())) d.useVersion("4.+"); }));',
            "project.getConfigurations().configureEach(c -> c.getResolutionStrategy().force("
            '"junit" + ":junit:4.+"));',
            "config.getResolutionStrategy();",
        ):
            with self.subTest(rule=rule):
                source.write_text(original + rule + "\n")
                with self.assertRaisesRegex(
                    ValueError,
                    "Gradle resolution overrides bypass the pinned catalog",
                ):
                    policy.check(self.root)
        source.write_text(original)
        fixture = (
            self.root
            / "android/build-logic/src/test/java/com/tntmux/buildlogic/Example.java"
        )
        fixture.parent.mkdir(parents=True)
        fixture.write_text("details.useTarget(target);\n")
        with self.assertRaisesRegex(
            ValueError, "Gradle resolution overrides bypass the pinned catalog"
        ):
            policy.check(self.root)

    def test_java_conventions_can_inspect_dependencies_and_resolved_edges(self):
        source = self.convention.with_name("BindingConsumersPlugin.java")
        source.write_text(
            "configuration.getDependencies().withType(ProjectDependency.class).all(dependency -> {});\n"
            "for (var edge : component.getDependencies()) {}\n"
        )
        policy.check(self.root)

    def test_java_declarations_keep_test_runtimes_out_of_production(self):
        source = self.convention.with_name("ExamplePlugin.java")
        with self.catalog.open("a") as catalog:
            catalog.write(
                'coverage-tool = { module = "org.jacoco:org.jacoco.core", version.ref = "jacoco" }\n'
                'sandbox = { module = "org.robolectric:robolectric", version.ref = "jacoco" }\n'
            )
        for alias, scope in (
            ("coverage-tool", "implementation"),
            ("sandbox", "debugImplementation"),
        ):
            with self.subTest(alias=alias, scope=scope):
                source.write_text(
                    f'project.getDependencies().add("{scope}", ModuleConventions.library(project, "{alias}"));\n'
                )
                with self.assertRaisesRegex(
                    ValueError,
                    "forbidden in production dependencies.*ExamplePlugin.java",
                ):
                    policy.check(self.root)

    def test_java_constraint_list_uses_only_supported_catalog_aliases(self):
        source = self.convention.with_name("ComposePlugin.java")
        with self.catalog.open("a") as catalog:
            catalog.write(
                'example = { module = "example:library", version.ref = "jacoco" }\n'
                'coverage-tool = { module = "org.jacoco:org.jacoco.core", version.ref = "jacoco" }\n'
            )
        original = (
            'List.of("example").forEach(alias -> project.getDependencies().getConstraints().add('
            '"implementation", ModuleConventions.library(project, alias).get()));\n'
        )
        source.write_text(original)
        policy.check(self.root)
        for alias, error in (
            ('"coverage-tool"', "forbidden in production dependencies"),
            ('"missing"', "unknown Gradle catalog library"),
            ("argument", "use a Gradle catalog alias"),
        ):
            with self.subTest(alias=alias):
                source.write_text(original.replace('"example"', alias))
                with self.assertRaisesRegex(
                    ValueError, error + ".*ComposePlugin.java"
                ):
                    policy.check(self.root)

    def test_new_module_must_opt_into_the_build_and_coverage_conventions(self):
        android = self.root / "android"
        (android / "settings.gradle.kts").write_text(
            'include(":app", ":feature:hosts")\n'
        )
        feature = android / "feature/hosts"
        feature.mkdir(parents=True)
        project = feature / "build.gradle.kts"
        lock = feature / "gradle.lockfile"
        lock.touch()
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        project.write_text('plugins { id("com.android.library") }\n')
        with self.assertRaisesRegex(ValueError, ":feature:hosts must apply"):
            policy.check(self.root)
        project.write_text('plugins { id("tntmux.feature") }\n')
        policy.check(self.root)

    def test_only_a_module_coverage_leaves_out_may_be_a_black_box_test(self):
        android = self.root / "android"
        smoke = android / "app/smoke"
        smoke.mkdir(parents=True)
        (smoke / "build.gradle.kts").write_text(
            'plugins { id("tntmux.android-test") }\n'
        )
        (smoke / "gradle.lockfile").touch()
        subprocess.run(
            ["git", "add", str(smoke / "gradle.lockfile")],
            cwd=self.root,
            check=True,
        )
        (android / "settings.gradle.kts").write_text(
            'include(":app", ":app:smoke")\n'
        )
        policy.check(self.root)
        with patch.dict(
            policy.android_sources.EXCLUSIONS["android_modules"], clear=True
        ):
            with self.assertRaisesRegex(
                ValueError, ":app:smoke must apply the build conventions"
            ):
                policy.check(self.root)

    def test_dependency_analysis_uses_a_committed_buildscript_lock(self):
        self.setup_dependency_analysis()
        lock = self.root / "android/buildscript-gradle.lockfile"
        lock.write_text(
            "com.autonomousapps:dependency-analysis-gradle-plugin:3.20.4=classpath\n"
        )
        with self.assertRaisesRegex(
            ValueError, "lock the dependency analysis plugin"
        ):
            policy.check(self.root)
        subprocess.run(["git", "add", str(lock)], cwd=self.root, check=True)
        policy.check(self.root)
        lock.write_text(lock.read_text().replace("3.20.4", "3.20.3"))
        with self.assertRaisesRegex(
            ValueError, "lock the dependency analysis plugin"
        ):
            policy.check(self.root)

    def test_dependency_analysis_locks_the_metadata_worker_in_analyzed_modules(
        self,
    ):
        self.setup_dependency_analysis()
        android = self.root / "android"
        (android / "buildscript-gradle.lockfile").write_text(
            "com.autonomousapps:dependency-analysis-gradle-plugin:3.20.4=classpath\n"
        )
        (android / "settings.gradle.kts").write_text(
            'include(":app", ":ffi", ":core:testing")\n'
        )
        for module in ("ffi", "core/testing"):
            directory = android / module
            directory.mkdir(parents=True)
            (directory / "build.gradle.kts").write_text(
                'plugins { id("tntmux.android-library") }\n'
            )
            (directory / "gradle.lockfile").touch()
        subprocess.run(["git", "add", "android"], cwd=self.root, check=True)
        original = self.lock.read_text()
        reader = "org.jetbrains.kotlin:kotlin-metadata-jvm"
        for entry in (
            "",
            f"{reader}:2.4.21=coverageCompileClasspath\n",
            f"{reader}:2.4.+=dependencyAnalysisKotlinMetadataClasspath\n",
        ):
            with self.subTest(entry=entry):
                self.lock.write_text(original + entry)
                with self.assertRaisesRegex(
                    ValueError,
                    "lock the dependency analysis metadata worker in android/app",
                ):
                    policy.check(self.root)
        exact = f"{reader}:2.4.21=dependencyAnalysisKotlinMetadataClasspath\n"
        self.lock.write_text(original + exact)
        with self.assertRaisesRegex(
            ValueError,
            "lock the dependency analysis metadata worker in android/core/testing",
        ):
            policy.check(self.root)
        (android / "core/testing/gradle.lockfile").write_text(exact)
        policy.check(self.root)

    def write_apk(self, dex=b"dex\nLcom/tntmux/MainActivity;", missing=None):
        apk = self.root / "app.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("classes2.dex", dex)
            for abi in APK_ABIS:
                for library in APK_JNI_LIBRARIES:
                    name = f"lib/{abi}/{library}"
                    if name != missing:
                        archive.writestr(name, b"native")
        return apk

    def test_an_ordinary_apk_carries_no_jacoco(self):
        for dex, leaked in (
            (b"dex\nLcom/tntmux/MainActivity;", False),
            (b"dex\nLorg/jacoco/agent/rt;", True),
        ):
            with self.subTest(leaked=leaked):
                apk = self.write_apk(dex)
                if leaked:
                    with self.assertRaisesRegex(ValueError, "JaCoCo leaked"):
                        policy.check_apk(apk)
                else:
                    policy.check_apk(apk)

    def test_an_ordinary_apk_requires_each_jni_library_for_each_supported_abi(
        self,
    ):
        for abi in APK_ABIS:
            for library in APK_JNI_LIBRARIES:
                missing = f"lib/{abi}/{library}"
                with self.subTest(missing=missing):
                    apk = self.write_apk(missing=missing)
                    with self.assertRaisesRegex(ValueError, missing):
                        policy.check_apk(apk)

    def test_an_ordinary_apk_requires_ffi_for_an_abi_packaged_by_other_libraries(
        self,
    ):
        props = self.root / policy.FFI_INPUTS
        props.parent.mkdir()
        props.write_text("library=tntmux_ffi\nabis=x86_64\n")
        missing = "lib/arm64-v8a/libtntmux_ffi.so"
        apk = self.write_apk(missing=missing)
        with self.assertRaisesRegex(ValueError, missing):
            policy.check_apk(apk, root=self.root)

    def test_ordinary_variant_cannot_enable_coverage(self):
        path = self.root / "android/app/build.gradle.kts"
        path.write_text(
            path.read_text()
            + '\ngetByName("debug") { enableAndroidTestCoverage = true }\n'
        )
        with self.assertRaises(ValueError):
            policy.check(self.root)

    def test_all_gradle_projects_isolate_coverage_flags(self):
        for project, script in (
            ("android", "build.gradle.kts"),
            ("android/programs", "build.gradle"),
        ):
            with self.subTest(project=project):
                directory = self.root / project
                directory.mkdir(exist_ok=True)
                lockfile = directory / "gradle.lockfile"
                lockfile.touch()
                subprocess.run(
                    ["git", "add", str(lockfile)], cwd=self.root, check=True
                )
                path = directory / script
                quote = '"' if script.endswith(".kts") else "'"
                allowed = f"""buildTypes.create({quote}coverage{quote}) {{
    if (false) {{ println("literal closing brace }}") }}
    enableUnitTestCoverage = true
}}
"""
                path.write_text(allowed)
                policy.check(self.root)
                for unsafe in (
                    'getByName("debug") { enableUnitTestCoverage = true }',
                    "release { enableAndroidTestCoverage true }",
                    'getByName("debug").setEnableUnitTestCoverage(true)',
                    'getByName("release").setTestCoverageEnabled(true)',
                    r'val note = "create(\"coverage\") {"; enableUnitTestCoverage = true',
                    '/* create("coverage") { */ enableUnitTestCoverage = true',
                    'create("coverage") { getByName("release").enableAndroidTestCoverage = true }',
                    'create("coverage") { getByName("debug") { enableAndroidTestCoverage = true } }',
                ):
                    with self.subTest(unsafe=unsafe):
                        path.write_text(allowed + unsafe)
                        with self.assertRaisesRegex(
                            ValueError,
                            "coverage flag enabled outside.*" + project,
                        ):
                            policy.check(self.root)
                path.write_text(allowed)

    def test_gradle_init_scripts_cannot_enable_coverage_on_shipped_variants(
        self,
    ):
        (self.root / "scripts/ci/shipping.gradle").write_text(
            "release { enableUnitTestCoverage true }\n"
        )
        with self.assertRaisesRegex(
            ValueError,
            "coverage flag enabled outside.*scripts/ci/shipping.gradle",
        ):
            policy.check(self.root)

    def test_python_dependencies_require_policy_extension(self):
        (self.root / "scripts/ci/unpinned.py").write_text("import requests\n")
        with self.assertRaises(ValueError):
            policy.check(self.root)

    def test_a_tool_imports_only_its_own_directorys_modules(self):
        (self.root / "scripts/dev").mkdir()
        (self.root / "scripts/dev/helper.py").write_text("import os\n")
        (self.root / "scripts/dev/tool.py").write_text("import helper\n")
        message = "standard-library/local-module only"
        try:
            policy.check(self.root)
        except ValueError as error:
            self.assertNotIn(message, str(error))
        (self.root / "scripts/ci/tool.py").write_text("import helper\n")
        with self.assertRaisesRegex(ValueError, message):
            policy.check(self.root)
        (self.root / "scripts/ci/tool.py").unlink()
        (self.root / "scripts/ci/ci_helper.py").write_text("import os\n")
        (self.root / "scripts/dev/tool.py").write_text("import ci_helper\n")
        with self.assertRaisesRegex(ValueError, message):
            policy.check(self.root)

    def test_python_manifest_requires_hash_policy(self):
        (self.root / "requirements.txt").write_text("requests\n")
        with self.assertRaises(ValueError):
            policy.check(self.root)

    def test_applied_script_and_discovery_bypass_rejected(self):
        path = self.root / "android/app/build.gradle.kts"
        original = path.read_text()
        for expression in (
            '"coverage.gradle.kts"',
            'file("coverage.gradle.kts")',
        ):
            with self.subTest(expression=expression):
                path.write_text(
                    original + "\napply(from = " + expression + ")\n"
                )
                with self.assertRaises(ValueError):
                    policy.check(self.root)

    def test_unmapped_android_sources_fail_closed(self):
        for relative in (
            "testDebug/kotlin/VariantTest.kt",
            "debug/kotlin/Variant.kt",
            "../custom/Outside.kt",
            "main/java/Unmeasured.java",
            "test/java/Uncounted.java",
        ):
            with self.subTest(source=relative):
                path = self.root / "android/app/src" / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(
                    "// Must map source/test coverage before introducing this source set.\n"
                )
                with self.assertRaises(ValueError):
                    policy.check(self.root)
                path.unlink()

    def test_measured_android_sources_remain_allowed(self):
        self.register_suites({})
        scripts = self.root / "scripts/android"
        scripts.mkdir(parents=True)
        runner = Path(__file__).resolve().parents[1] / "android"
        for name in ("run-coverage.sh", "run-device-tests.sh"):
            (scripts / name).write_text((runner / name).read_text())
        for folder in ("main", "test", "androidTest"):
            path = self.root / "android/app/src" / folder / "kotlin/Measured.kt"
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("// Included in source/test inventory.\n")
        policy.check(self.root)

    def test_build_logic_tests_and_fixtures_belong_to_their_own_build(self):
        directory = self.root / "android/build-logic/src/test"
        for source in (
            "kotlin/com/tntmux/buildlogic/ExampleTest.kt",
            "fixtures/dependency-analysis/src/main/kotlin/com/tntmux/buildlogic/canary/Canary.kt",
        ):
            path = directory / source
            path.parent.mkdir(parents=True)
            path.write_text("class Example\n")
        policy.check(self.root)


if __name__ == "__main__":
    unittest.main()
