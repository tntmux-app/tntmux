import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from unittest.mock import patch

from host_test_tasks import gradle_test_options, main, tasks_for, test_classes


class HostTestTaskTests(unittest.TestCase):
    classes = [
        (":app:testCoverageUnitTest", "com.tntmux.NavigationTest"),
        (":core:model:test", "com.tntmux.core.model.CodecTest"),
        (
            ":feature:hosts:testCoverageUnitTest",
            "com.tntmux.feature.hosts.HostTest",
        ),
    ]

    def test_discovers_both_android_and_jvm_conventions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for module, plugin in (
                ("app", "tntmux.android-application"),
                ("core/model", "tntmux.jvm-library"),
                ("feature/hosts", "tntmux.feature"),
            ):
                project = root / "android" / module
                sources = project / "src/test/kotlin"
                sources.mkdir(parents=True)
                (project / "build.gradle.kts").write_text(
                    f'// id("com.android.library")\nplugins {{ id("{plugin}") }}\n'
                )
                (sources / "ModuleTest.kt").write_text(
                    "package com.tntmux\nclass ModuleTest\n"
                )
            (root / "android/settings.gradle.kts").write_text(
                'include(":app", ":core:model", ":feature:hosts")\n'
            )
            self.assertEqual(
                [
                    (":app:testCoverageUnitTest", "com.tntmux.ModuleTest"),
                    (":core:model:test", "com.tntmux.ModuleTest"),
                    (
                        ":feature:hosts:testCoverageUnitTest",
                        "com.tntmux.ModuleTest",
                    ),
                ],
                list(test_classes(root)),
            )
            self.assertEqual(
                [
                    (":app:testDebugUnitTest", "com.tntmux.ModuleTest"),
                    (":core:model:test", "com.tntmux.ModuleTest"),
                    (
                        ":feature:hosts:testDebugUnitTest",
                        "com.tntmux.ModuleTest",
                    ),
                ],
                list(test_classes(root, debug=True)),
            )

    def test_fresh_coverage_leaves_out_test_tasks_from_nested_builds(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture = "build-logic/src/test/fixtures/jvm-robolectric"
            for module, plugin in (
                ("app", "tntmux.android-application"),
                (fixture, "org.jetbrains.kotlin.jvm"),
            ):
                project = root / "android" / module
                sources = project / "src/test/kotlin"
                sources.mkdir(parents=True)
                (project / "build.gradle.kts").write_text(
                    f'plugins {{ id("{plugin}") }}\n'
                )
                (sources / "ModuleTest.kt").write_text(
                    "package com.tntmux\nclass ModuleTest\n"
                )
            (root / "android/settings.gradle.kts").write_text(
                f'include(":app")\nincludeBuild("{fixture}")\n'
            )
            (root / "android" / fixture / "settings.gradle.kts").write_text(
                'rootProject.name = "jvm-robolectric"\n'
            )

            self.assertEqual(
                [":app:testCoverageUnitTest", "--rerun"],
                tasks_for(list(test_classes(root)), [], fresh=True),
            )

    def test_unfiltered_fresh_coverage_includes_tasks_with_annotated_test_classes(
        self,
    ):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for module in ("programs", "empty"):
                project = root / "android" / module
                sources = project / "src/test/kotlin"
                sources.mkdir(parents=True)
                (project / "build.gradle.kts").write_text(
                    'plugins { id("tntmux.jvm-library") }\n'
                )
            (root / "android/settings.gradle.kts").write_text(
                'include(":programs", ":empty")\n'
            )
            (
                root / "android/programs/src/test/kotlin/ReplayTest.kt"
            ).write_text(
                "package com.tntmux.programs\n@RunWith(JUnit4::class) class ReplayTest\n"
            )

            with (
                patch(
                    "host_test_tasks.__file__",
                    str(root / "scripts/ci/host_test_tasks.py"),
                ),
                patch(
                    "sys.argv",
                    ["host_test_tasks.py", "--coverage-options", "--fresh"],
                ),
                patch.dict(os.environ, {}, clear=True),
                contextlib.redirect_stdout(io.StringIO()) as output,
            ):
                main()
            self.assertEqual(
                [":programs:test", "--rerun"], output.getvalue().splitlines()
            )

    def test_debug_cli_selects_debug_tasks_and_rejects_coverage_options(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for module, plugin, cls in (
                ("app", "tntmux.android-application", "AppTest"),
                ("core/model", "tntmux.jvm-library", "ModelTest"),
            ):
                project = root / "android" / module
                sources = project / "src/test/kotlin"
                sources.mkdir(parents=True)
                (project / "build.gradle.kts").write_text(
                    f'plugins {{ id("{plugin}") }}\n'
                )
                (sources / f"{cls}.kt").write_text(
                    f"package com.tntmux\nclass {cls}\n"
                )
            (root / "android/settings.gradle.kts").write_text(
                'include(":app", ":core:model")\n'
            )

            with (
                patch(
                    "host_test_tasks.__file__",
                    str(root / "scripts/ci/host_test_tasks.py"),
                ),
                patch("sys.argv", ["host_test_tasks.py", "--debug"]),
                patch.dict(os.environ, {}, clear=True),
                contextlib.redirect_stdout(io.StringIO()) as output,
            ):
                main()
            self.assertEqual(
                [":app:testDebugUnitTest", ":core:model:test"],
                output.getvalue().splitlines(),
            )

            with (
                patch(
                    "host_test_tasks.__file__",
                    str(root / "scripts/ci/host_test_tasks.py"),
                ),
                patch(
                    "sys.argv",
                    [
                        "host_test_tasks.py",
                        "--debug",
                        "--test-options",
                        "--",
                        "*AppTest",
                    ],
                ),
                patch.dict(os.environ, {}, clear=True),
                contextlib.redirect_stdout(io.StringIO()) as output,
            ):
                main()
            self.assertEqual(
                [":app:testDebugUnitTest", "--tests", "*AppTest"],
                output.getvalue().splitlines(),
            )

            with (
                patch(
                    "host_test_tasks.__file__",
                    str(root / "scripts/ci/host_test_tasks.py"),
                ),
                patch(
                    "sys.argv",
                    ["host_test_tasks.py", "--debug", "--coverage-options"],
                ),
                contextlib.redirect_stderr(io.StringIO()) as err,
                self.assertRaises(SystemExit) as exited,
            ):
                main()
            self.assertEqual(2, exited.exception.code)
            self.assertIn(
                "--debug cannot be combined with --coverage-options",
                err.getvalue(),
            )

    def test_each_filter_follows_its_module(self):
        self.assertEqual(
            [
                ":core:model:test",
                "--tests",
                "*CodecTest",
                ":feature:hosts:testCoverageUnitTest",
                "--tests",
                "com.tntmux.feature.hosts.HostTest.imports*",
            ],
            tasks_for(
                self.classes,
                ["*CodecTest", "com.tntmux.feature.hosts.HostTest.imports*"],
            ),
        )
        self.assertEqual(
            [":core:model:test", "--tests", "CodecTest.roundTrip"],
            tasks_for(self.classes, ["CodecTest.roundTrip"]),
        )

    def test_typo_fails_before_gradle(self):
        with self.assertRaisesRegex(ValueError, "no host test class matches"):
            tasks_for(self.classes, ["*CodexTest"])

    def test_fresh_runs_rerun_only_the_selected_test_tasks(self):
        self.assertEqual(
            [
                ":core:model:test",
                "--rerun",
                "--tests",
                "CodecTest",
                ":feature:hosts:testCoverageUnitTest",
                "--rerun",
                "--tests",
                "HostTest",
            ],
            tasks_for(self.classes, ["CodecTest", "HostTest"], fresh=True),
        )

    def test_recording_paths_and_seeds_are_declared_inputs(self):
        self.assertEqual([], gradle_test_options({}))
        with (
            tempfile.TemporaryDirectory(
                prefix="recordings with spaces "
            ) as directory,
            patch("host_test_tasks.secrets.randbits", return_value=42),
        ):
            self.assertEqual(
                [
                    "-PtntmuxKeyboardSeed=42",
                    "-PtntmuxKeyboardSeedCount=3",
                    f"-PtntmuxProgramRecordings={Path(directory).resolve()}",
                ],
                gradle_test_options(
                    {
                        "TNTMUX_KEYBOARD_SEEDS": "fresh",
                        "TNTMUX_KEYBOARD_SEED_COUNT": "3",
                        "TNTMUX_PROGRAM_RECORDINGS": directory,
                    }
                ),
            )

    def test_termlib_report_routes_filters_and_merges_the_selected_probes(self):
        repo = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            for path in (
                "scripts/android",
                "scripts/dev",
                "scripts/ci",
                "android",
                "bin",
            ):
                (root / path).mkdir(parents=True)
            shutil.copyfile(
                repo / "scripts/ci/host_test_tasks.py",
                root / "scripts/ci/host_test_tasks.py",
            )
            (root / "android/settings.gradle.kts").write_text(
                'include(":core:workspace", ":feature:desktop")\n'
            )
            for module, plugin, cases in (
                (
                    "core/workspace",
                    "tntmux.android-library",
                    ["WorkspaceCoordinatorTest"],
                ),
                (
                    "feature/desktop",
                    "tntmux.feature",
                    ["DesktopLayoutTest", "DesktopAccessibilityTest"],
                ),
            ):
                project = root / "android" / module
                sources = project / "src/test/kotlin"
                sources.mkdir(parents=True)
                (project / "build.gradle.kts").write_text(
                    f'plugins {{ id("{plugin}") }}\n'
                )
                (sources / "Cases.kt").write_text(
                    "package com.tntmux\n"
                    + "".join(f"class {case}\n" for case in cases)
                )
            script = root / "scripts/android/termlib-coverage.sh"
            shutil.copyfile(
                repo / "scripts/android/termlib-coverage.sh", script
            )
            init_script = root / "scripts/android/termlib-coverage.init.gradle"
            shutil.copyfile(
                repo / "scripts/android/termlib-coverage.init.gradle",
                init_script,
            )
            (root / "scripts/dev/jacoco_jars.py").write_text(
                "def classpath(): return 'verified-jacoco'\n"
            )
            gradle = root / "android/gradlew"
            gradle.write_text(
                textwrap.dedent("""\
                #!/usr/bin/env python3
                import json
                from pathlib import Path
                import sys

                arguments = sys.argv[1:]
                if arguments.count("--init-script") != 1:
                    sys.exit("missing or repeated termlib init script")
                init_script = Path(arguments[arguments.index("--init-script") + 1])
                expected_init_script = Path("../scripts/android/termlib-coverage.init.gradle").resolve()
                if init_script != expected_init_script or not init_script.read_text().strip():
                    sys.exit("wrong or empty termlib init script")
                Path("../gradle-args.json").write_text(json.dumps(arguments))
                Path("termlib/build/intermediates/built_in_kotlinc/coverage/compileCoverageKotlin/classes").mkdir(
                    parents=True, exist_ok=True)
                for argument in arguments:
                    if argument.endswith(":testCoverageUnitTest") and not Path("../skip-probes").is_file():
                        module, task = argument.rsplit(":", 1)
                        file = Path(module[1:].replace(":", "/")) / "build/termlib-coverage" / (task + ".exec")
                        file.parent.mkdir(parents=True, exist_ok=True)
                        file.write_bytes(b"probe")
                """)
            )
            gradle.chmod(0o755)
            java = root / "bin/java"
            java.write_text(
                textwrap.dedent("""\
                #!/usr/bin/env python3
                import json
                from pathlib import Path
                import sys

                Path("report-args.json").write_text(json.dumps(sys.argv[1:]))
                print("org/connectbot/terminal/Example.kt\\t1\\tFULLY_COVERED\\t0\\t2")
                """)
            )
            java.chmod(0o755)
            env = dict(
                os.environ,
                PATH=f"{root / 'bin'}{os.pathsep}{os.environ['PATH']}",
                PYTHONPATH=str(repo / "scripts/ci"),
            )
            env.pop("JAVA_HOME", None)
            command = [
                "bash",
                str(script),
                "coverage.json",
                "--tests",
                "WorkspaceCoordinatorTest",
                "--tests",
                "DesktopLayoutTest",
                "--tests",
                "DesktopAccessibilityTest",
            ]
            subprocess.run(
                command,
                cwd=root,
                env=env,
                check=True,
                capture_output=True,
                timeout=20,
            )
            self.assertEqual(
                [
                    "--console=plain",
                    "--init-script",
                    str(init_script),
                    "-PtntmuxCoverage=true",
                    ":termlib:compileCoverageKotlin",
                    ":core:workspace:testCoverageUnitTest",
                    "--tests",
                    "WorkspaceCoordinatorTest",
                    ":feature:desktop:testCoverageUnitTest",
                    "--tests",
                    "DesktopLayoutTest",
                    "--tests",
                    "DesktopAccessibilityTest",
                ],
                json.loads((root / "gradle-args.json").read_text()),
            )
            args = json.loads((root / "report-args.json").read_text())
            self.assertEqual(
                [
                    str(
                        root
                        / "android"
                        / module
                        / "build/termlib-coverage/testCoverageUnitTest.exec"
                    )
                    for module in ("core/workspace", "feature/desktop")
                ],
                args[3 : args.index("--")],
            )
            self.assertEqual(
                {"branch": [2, 2], "line": [1, 1]},
                json.loads((root / "coverage.json").read_text())["files"][
                    "org/connectbot/terminal/Example.kt"
                ],
            )

            (root / "skip-probes").touch()
            result = subprocess.run(
                command,
                cwd=root,
                env=env,
                capture_output=True,
                text=True,
                timeout=20,
            )
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("missing " + args[3], result.stderr)
