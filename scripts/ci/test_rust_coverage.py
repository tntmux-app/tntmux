"""Tests for scripts/ci/rust_coverage.py (Rust line and region coverage, read by the coverage gate)."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import rust_coverage
import rust_targets


class RustCoverage(unittest.TestCase):
    def test_coverage_uses_a_separate_persistent_ci_target(self):
        default_work = rust_coverage.ROOT / ".ci/rust-coverage"
        cases = [
            (
                "true",
                "cache/ci/cargo/",
                [],
                default_work,
                "cache/ci/cargo-coverage",
            ),
            ("true", "", [], default_work, None),
            (
                "true",
                "cache/ci/cargo",
                ["--work", "scratch"],
                Path("scratch"),
                None,
            ),
            ("false", "local-target", [], default_work, None),
        ]
        for ci, cargo, options, work, target in cases:
            with (
                self.subTest(ci=ci, cargo=cargo, options=options),
                patch.dict(
                    os.environ, GITHUB_ACTIONS=ci, CARGO_TARGET_DIR=cargo
                ),
                patch.object(
                    sys,
                    "argv",
                    ["rust_coverage.py", "measure", "--plain", "out", *options],
                ),
                patch.object(
                    rust_coverage, "measure", return_value=[]
                ) as measure,
            ):
                rust_coverage.main()
                measure.assert_called_once_with(
                    Path("out"),
                    work,
                    None,
                    False,
                    target=Path(target) if target else None,
                )

    def test_a_warm_target_is_kept_and_previous_profiles_are_removed(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            work = root / "work"
            stale = work / "profiles/plain/stale.profraw"
            stale.parent.mkdir(parents=True)
            stale.touch()
            target = root / "cargo-coverage"
            target.mkdir()
            artifact = target / "cached-artifact"
            artifact.touch()

            def stop_at_compile(argv, *, env, **kwargs):
                self.assertEqual(str(target), env["CARGO_TARGET_DIR"])
                self.assertEqual(
                    str(stale.parent / "%p-%m.profraw"),
                    env["LLVM_PROFILE_FILE"],
                )
                self.assertFalse(stale.exists())
                self.assertTrue(artifact.exists())
                raise subprocess.CalledProcessError(1, argv)

            with (
                patch.object(rust_coverage, "ROOT", root),
                patch.object(rust_coverage, "tools", return_value=root),
                patch.object(
                    rust_coverage.subprocess, "run", side_effect=stop_at_compile
                ),
                self.assertRaises(subprocess.CalledProcessError),
            ):
                rust_coverage.measure(root / "out.json", work, target=target)

    def test_executables_are_cargos_tests_and_the_binaries_they_run(self):
        messages = "\n".join(
            [
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "executable": "/t/deps/core-1",
                        "profile": {"test": True},
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "executable": "/t/debug/fixture",
                        "profile": {"test": False},
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "executable": None,
                        "profile": {"test": True},
                    }
                ),
                json.dumps({"reason": "build-finished", "success": True}),
                "warning: not json",
            ]
        )
        self.assertEqual(
            ["/t/debug/fixture", "/t/deps/core-1"],
            rust_coverage.executables(messages),
        )

    def test_executables_exclude_uniffi_bindgen(self):
        messages = "\n".join(
            [
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "target": {"name": "tntmux_core", "kind": ["lib"]},
                        "executable": "/t/deps/tntmux_core-1",
                        "profile": {"test": True},
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                        "executable": "/t/debug/uniffi-bindgen",
                        "profile": {"test": False},
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                        "executable": "/t/deps/uniffi_bindgen-2",
                        "profile": {"test": True},
                    }
                ),
            ]
        )
        self.assertEqual(
            ["/t/deps/tntmux_core-1"],
            rust_coverage.executables(messages),
        )

    def test_test_threads_respects_cpu_budget_and_caps_at_four(self):
        for workers, expected in (("8", 4), ("4", 4), ("2", 2), ("1", 1)):
            with (
                self.subTest(workers=workers),
                patch.dict(os.environ, {"TNTMUX_CI_WORKERS": workers}),
            ):
                self.assertEqual(expected, rust_coverage.test_threads())
        with (
            patch.dict(os.environ, {"TNTMUX_CI_WORKERS": "0"}),
            self.assertRaises(ValueError),
        ):
            rust_coverage.test_threads()
        with patch.dict(os.environ, {"TNTMUX_CI_WORKERS": ""}):
            if hasattr(os, "sched_getaffinity"):
                with patch.object(
                    rust_coverage.os,
                    "sched_getaffinity",
                    return_value={0, 1, 2},
                ):
                    self.assertEqual(3, rust_coverage.test_threads())
            with (
                patch.object(rust_coverage.os, "cpu_count", return_value=2),
                patch.object(
                    rust_coverage,
                    "os",
                    type(
                        "FakeOs",
                        (),
                        {"environ": {}, "cpu_count": staticmethod(lambda: 2)},
                    )(),
                ),
            ):
                self.assertEqual(2, rust_coverage.test_threads())

    def test_integration_tests_and_bindings_artifacts_parse_cargo_json(self):
        messages = "\n".join(
            [
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "manifest_path": "/repo/crates/tntmux-core/Cargo.toml",
                        "target": {"name": "control_live", "kind": ["test"]},
                        "profile": {"test": True},
                        "executable": "/t/deps/control_live-1",
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "manifest_path": "/repo/crates/tntmux-ffi/Cargo.toml",
                        "target": {
                            "name": "tntmux_ffi",
                            "kind": ["cdylib", "rlib"],
                            "crate_types": ["cdylib", "rlib"],
                        },
                        "profile": {"test": False},
                        "executable": None,
                        "filenames": [
                            "/t/deps/libtntmux_ffi.so",
                            "/t/deps/libtntmux_ffi.rlib",
                        ],
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "manifest_path": "/repo/crates/tntmux-ffi/Cargo.toml",
                        "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                        "profile": {"test": False},
                        "executable": "/t/debug/uniffi-bindgen",
                    }
                ),
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "manifest_path": "/repo/crates/tntmux-ffi/Cargo.toml",
                        "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                        "profile": {"test": True},
                        "executable": "/t/deps/uniffi_bindgen-9",
                    }
                ),
            ]
        )
        self.assertEqual(
            {
                ("tntmux-core", "control_live"): (
                    "/t/deps/control_live-1",
                    Path("/repo/crates/tntmux-core"),
                )
            },
            rust_coverage.integration_tests(messages),
        )
        self.assertEqual(
            ("/t/deps/libtntmux_ffi.so", "/t/debug/uniffi-bindgen"),
            rust_coverage.bindings_artifacts(messages),
        )
        with self.assertRaises(ValueError):
            rust_coverage.bindings_artifacts("")
        ambiguous = "\n".join(
            [
                messages,
                json.dumps(
                    {
                        "reason": "compiler-artifact",
                        "manifest_path": "/repo/crates/tntmux-core/Cargo.toml",
                        "target": {"name": "control_live", "kind": ["test"]},
                        "profile": {"test": True},
                        "executable": "/t/deps/control_live-2",
                    }
                ),
            ]
        )
        with self.assertRaises(ValueError):
            rust_coverage.integration_tests(ambiguous)

    def test_measure_sets_line_tables_only_debuginfo_without_overriding_env(
        self,
    ):
        cases = [
            ({}, "line-tables-only", "line-tables-only"),
            (
                {"CARGO_PROFILE_DEV_DEBUG": "2"},
                "2",
                "line-tables-only",
            ),
            (
                {
                    "CARGO_PROFILE_DEV_DEBUG": "0",
                    "CARGO_PROFILE_TEST_DEBUG": "full",
                },
                "0",
                "full",
            ),
        ]
        for overrides, want_dev, want_test in cases:
            with (
                self.subTest(overrides=overrides),
                tempfile.TemporaryDirectory() as temp,
            ):
                root = Path(temp)
                seen = {}

                def stop_at_compile(argv, *, env, **kwargs):
                    seen["dev"] = env["CARGO_PROFILE_DEV_DEBUG"]
                    seen["test"] = env["CARGO_PROFILE_TEST_DEBUG"]
                    raise subprocess.CalledProcessError(1, argv)

                base_env = {
                    k: v
                    for k, v in os.environ.items()
                    if k not in rust_coverage.DEBUGINFO_ENV_VARS
                }
                base_env.update(overrides)
                with (
                    patch.dict(os.environ, base_env, clear=True),
                    patch.object(rust_coverage, "ROOT", root),
                    patch.object(rust_coverage, "tools", return_value=root),
                    patch.object(
                        rust_coverage.subprocess,
                        "run",
                        side_effect=stop_at_compile,
                    ),
                    self.assertRaises(subprocess.CalledProcessError),
                ):
                    rust_coverage.measure(root / "out.json", root / "work")
                self.assertEqual(want_dev, seen["dev"])
                self.assertEqual(want_test, seen["test"])

    def test_measure_runs_prebuilt_targets_in_parallel_isolates_soak_and_reuses_jvm_bindings(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            work = root / "work"
            artifacts = [
                {
                    "reason": "compiler-artifact",
                    "manifest_path": str(
                        root / "crates/tntmux-core/Cargo.toml"
                    ),
                    "target": {"name": "tntmux_core", "kind": ["lib"]},
                    "profile": {"test": True},
                    "executable": "/t/deps/tntmux_core-1",
                },
                {
                    "reason": "compiler-artifact",
                    "manifest_path": str(root / "crates/tntmux-ffi/Cargo.toml"),
                    "target": {
                        "name": "tntmux_ffi",
                        "kind": ["cdylib", "rlib"],
                        "crate_types": ["cdylib", "rlib"],
                    },
                    "profile": {"test": False},
                    "executable": None,
                    "filenames": [
                        "/t/deps/libtntmux_ffi.so",
                        "/t/deps/libtntmux_ffi.rlib",
                    ],
                },
                {
                    "reason": "compiler-artifact",
                    "manifest_path": str(root / "crates/tntmux-ffi/Cargo.toml"),
                    "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                    "profile": {"test": False},
                    "executable": "/t/debug/uniffi-bindgen",
                },
                {
                    "reason": "compiler-artifact",
                    "manifest_path": str(root / "crates/tntmux-ffi/Cargo.toml"),
                    "target": {"name": "uniffi-bindgen", "kind": ["bin"]},
                    "profile": {"test": True},
                    "executable": "/t/deps/uniffi_bindgen-2",
                },
            ]
            for listed in (rust_targets.LOCAL_TMUX, rust_targets.HARNESS):
                for package, name in rust_targets.target_pairs(listed):
                    artifacts.append(
                        {
                            "reason": "compiler-artifact",
                            "manifest_path": str(
                                root / "crates" / package / "Cargo.toml"
                            ),
                            "target": {"name": name, "kind": ["test"]},
                            "profile": {"test": True},
                            "executable": f"/t/deps/{name}-hash",
                        }
                    )
            build_stdout = "\n".join(json.dumps(item) for item in artifacts)
            calls = []
            cov_calls = []

            def fake_run(argv, *, cwd=None, env=None, **kwargs):
                calls.append((list(argv), cwd, dict(env or {})))
                if argv[:2] == ["cargo", "test"] and "--no-run" in argv:
                    return subprocess.CompletedProcess(
                        argv, 0, stdout=build_stdout, stderr=""
                    )
                if argv and argv[0].endswith("scripts/jvm/run-jvm-test.py"):
                    meta = root / "target/uniffi-kotlin/.tntmux-library.json"
                    meta.parent.mkdir(parents=True, exist_ok=True)
                    meta.write_text(
                        json.dumps({"library": env["TNTMUX_FFI_LIBRARY"]})
                    )
                return subprocess.CompletedProcess(
                    argv, 0, stdout="", stderr=""
                )

            def fake_check_output(argv, **kwargs):
                if "--version" in argv:
                    return "LLVM version 23.1.1\n"
                cov_calls.append(list(argv))
                return json.dumps({"data": [{"files": [], "functions": []}]})

            with (
                patch.dict(os.environ, {"TNTMUX_CI_WORKERS": "6"}),
                patch.object(rust_coverage, "ROOT", root),
                patch.object(rust_coverage, "tools", return_value=root),
                patch.object(rust_coverage, "pin", return_value="1.99.0"),
                patch.object(
                    rust_coverage.subprocess, "run", side_effect=fake_run
                ),
                patch.object(
                    rust_coverage.subprocess,
                    "check_output",
                    side_effect=fake_check_output,
                ),
            ):
                reports = rust_coverage.measure(
                    root / "plain.json",
                    work,
                    root / "full.json",
                    jvm=True,
                )

            self.assertEqual(2, len(reports))
            self.assertEqual(
                [
                    "cargo",
                    "test",
                    *rust_targets.COVERAGE_JVM_CARGO_ARGS,
                    "--no-run",
                    "--message-format=json",
                ],
                calls[0][0],
            )
            self.assertEqual(
                ["cargo", "test", *rust_targets.COVERAGE_JVM_CARGO_ARGS],
                calls[1][0],
            )
            # Only `build` and `workspace tests` invoke Cargo; integration
            # targets execute their prebuilt binaries directly.
            cargo_calls = [argv for argv, _, _ in calls if argv[0] == "cargo"]
            self.assertEqual(2, len(cargo_calls))

            local_calls = [
                (argv, cwd, env)
                for argv, cwd, env in calls
                if argv[0].startswith("/t/deps/")
                and "TNTMUX_DOCKER_HARNESS" not in env
            ]
            self.assertEqual(
                [
                    (
                        [
                            f"/t/deps/{name}-hash",
                            "--include-ignored",
                            "--test-threads=4",
                        ],
                        root / "crates" / package,
                    )
                    for package, name in rust_targets.target_pairs(
                        rust_targets.LOCAL_TMUX
                    )
                ],
                [(argv, cwd) for argv, cwd, _ in local_calls],
            )

            harness_calls = [
                (argv, cwd, env)
                for argv, cwd, env in calls
                if argv[0].startswith("/t/deps/")
                and env.get("TNTMUX_DOCKER_HARNESS") == "1"
            ]
            parallel = rust_targets.harness_targets(isolated=False)
            isolated = rust_targets.harness_targets(isolated=True)
            expected_harness = [
                (
                    [
                        f"/t/deps/{name}-hash",
                        "--include-ignored",
                        "--test-threads=4",
                    ],
                    root / "crates" / package,
                )
                for package, name in parallel
            ] + [
                (
                    [
                        f"/t/deps/{name}-hash",
                        "--include-ignored",
                        "--test-threads=1",
                    ],
                    root / "crates" / package,
                )
                for package, name in isolated
            ]
            self.assertEqual(
                expected_harness,
                [(argv, cwd) for argv, cwd, _ in harness_calls],
            )

            jvm_calls = [
                (argv, env)
                for argv, _, env in calls
                if argv[0] == str(root / "scripts/jvm/run-jvm-test.py")
            ]
            self.assertEqual(1, len(jvm_calls))
            self.assertEqual(
                "/t/deps/libtntmux_ffi.so",
                jvm_calls[0][1]["TNTMUX_FFI_LIBRARY"],
            )
            self.assertEqual(
                "/t/debug/uniffi-bindgen",
                jvm_calls[0][1]["TNTMUX_UNIFFI_BINDGEN"],
            )

            self.assertEqual(2, len(cov_calls))
            plain_cov, full_cov = cov_calls
            self.assertNotIn("/t/debug/uniffi-bindgen", plain_cov)
            self.assertNotIn("/t/deps/uniffi_bindgen-2", plain_cov)
            self.assertNotIn("/t/deps/libtntmux_ffi.so", plain_cov)
            self.assertNotIn("/t/debug/uniffi-bindgen", full_cov)
            self.assertNotIn("/t/deps/uniffi_bindgen-2", full_cov)
            self.assertIn("/t/deps/libtntmux_ffi.so", full_cov)

    def test_measure_plain_omits_bindgen_and_fails_on_missing_test_binary(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            build_stdout = json.dumps(
                {
                    "reason": "compiler-artifact",
                    "manifest_path": str(
                        root / "crates/tntmux-core/Cargo.toml"
                    ),
                    "target": {"name": "tntmux_core", "kind": ["lib"]},
                    "profile": {"test": True},
                    "executable": "/t/deps/tntmux_core-1",
                }
            )
            seen = []

            def fake_run(argv, **kwargs):
                seen.append(list(argv))
                return subprocess.CompletedProcess(
                    argv, 0, stdout=build_stdout, stderr=""
                )

            with (
                patch.object(rust_coverage, "ROOT", root),
                patch.object(rust_coverage, "tools", return_value=root),
                patch.object(
                    rust_coverage.subprocess, "run", side_effect=fake_run
                ),
                self.assertRaisesRegex(
                    ValueError, "missing compiled test binary"
                ),
            ):
                rust_coverage.measure(root / "plain.json", root / "work")
            self.assertEqual(
                [
                    "cargo",
                    "test",
                    *rust_targets.COVERAGE_CARGO_ARGS,
                    "--no-run",
                    "--message-format=json",
                ],
                seen[0],
            )

    def test_test_modules_are_found_by_their_braces_past_strings_chars_and_comments(
        self,
    ):
        source = "\n".join(
            [
                "fn production() { let s = \"}\"; let c = '}'; }",  # 1
                "#[cfg(test)]",  # 2
                "#[allow(unused)]",  # 3
                "mod tests {",  # 4
                "    // a } in a comment",  # 5
                "    /* and } in /* a nested */ block */",  # 6
                "    fn t() { let r = r#\"}\"#; let q = '\\''; let l: &'static str = \"{\"; }",  # 7
                "}",  # 8
                "fn after() {}",  # 9
                "#[cfg(test)]",  # 10
                "mod helpers_tests;",  # 11: out of line, a *_tests file
            ]
        )
        self.assertEqual([(4, 8)], rust_coverage.test_ranges(source))
        # cfg(not(test)) is production; other test cfgs aren't read, so they fail rather than count as production.
        self.assertEqual(
            [], rust_coverage.test_ranges("#[cfg(not(test))]\nfn real() {}\n")
        )
        # An out-of-line test module named otherwise would be measured as production.
        for unread in (
            "#[cfg(all(test, unix))]\nmod t {\n}\n",
            "#[cfg(test)] mod t {\n}\n",
            "#[cfg(test)]\nmod helpers;\n",
        ):
            with self.assertRaises(ValueError):
                rust_coverage.test_ranges(unread)
        self.assertTrue(rust_coverage.inside(8, [(4, 8)]))
        self.assertFalse(rust_coverage.inside(9, [(4, 8)]))

    def test_async_trait_items_are_found_by_their_braces(self):
        source = "\n".join(
            [
                "fn a() {}",  # 1
                "#[async_trait]",  # 2
                "impl Connection for C {",  # 3
                "    async fn exec(&self) {",  # 4
                '        let s = "}";',  # 5
                "    }",  # 6
                "}",  # 7
                "fn b() {}",
            ]
        )  # 8
        self.assertEqual([(2, 7)], rust_coverage.unmapped_ranges(source))
        self.assertEqual([], rust_coverage.unmapped_ranges("fn a() {}\n"))
        for unread in (
            "#[async_trait(?Send)]\nimpl A for B {\n}\n",
            "#[async_trait::async_trait]\nimpl A for B {\n}\n",
        ):
            with self.subTest(unread=unread), self.assertRaises(ValueError):
                rust_coverage.unmapped_ranges(unread)

    def test_lines_count_as_llvm_cov_does_without_skipped_ones(self):
        # [line, col, count, has_count, is_entry, is_gap]
        segments = [
            [1, 1, 5, True, True, False],  # line 1 starts a counted region
            [3, 1, 0, True, True, False],  # line 3: an uncovered region
            [4, 1, 0, True, False, True],  # line 4 starts a gap
            [6, 1, 2, True, True, False],  # line 6: covered, in a test module
            [7, 1, 0, False, False, False],
        ]  # line 7: no count from here on
        # Lines 1-2 covered (line 2 runs on in line 1's region), 3 uncovered, 4-5 a gap, 6 skipped.
        self.assertEqual(
            {1: True, 2: True, 3: False},
            rust_coverage.line_states(segments, [(6, 6)]),
        )
        self.assertEqual([2, 3], rust_coverage.line_counts(segments, [(6, 6)]))
        self.assertEqual([3, 4], rust_coverage.line_counts(segments, []))

    def test_only_the_production_crates_sources_are_measured_without_test_modules(
        self,
    ):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "crates/tntmux-core/src").mkdir(parents=True)
            (root / "crates/tntmux-core/src/ops.rs").write_text(
                "fn a() {\n}\nfn b() {\n}\n#[cfg(test)]\nmod tests {\n    fn t() {}\n}\n"
            )
            ops = str(root / "crates/tntmux-core/src/ops.rs")
            other = [
                str(root / name)
                for name in (
                    "crates/tntmux-core/tests/live.rs",
                    "crates/tntmux-harness/src/lib.rs",
                    "crates/tntmux-core/src/control/model/mouse_tests.rs",
                )
            ]
            export = {
                "data": [
                    {
                        "files": [
                            {
                                "filename": ops,
                                "segments": [
                                    [1, 1, 3, True, True, False],
                                    [3, 1, 0, True, True, False],
                                    [5, 1, 0, False, False, False],
                                    [7, 5, 4, True, True, False],
                                    [7, 15, 0, False, False, False],
                                ],
                            },
                            *(
                                {
                                    "filename": name,
                                    "segments": [[1, 1, 1, True, True, False]],
                                }
                                for name in other
                            ),
                            {
                                "filename": "/home/u/.cargo/registry/src/x/lib.rs",
                                "segments": [[1, 1, 1, True, True, False]],
                            },
                        ],
                        "functions": [
                            # a(): covered, in two instantiations (one region); b(): not; t(): a test.
                            {
                                "filenames": [ops],
                                "regions": [[1, 8, 2, 2, 3, 0, 0, 0]],
                            },
                            {
                                "filenames": [ops],
                                "regions": [[1, 8, 2, 2, 0, 0, 0, 0]],
                            },
                            {
                                "filenames": [ops],
                                "regions": [
                                    [3, 8, 4, 2, 0, 0, 0, 0],
                                    [3, 9, 3, 10, 7, 0, 0, 1],
                                ],
                            },
                            {
                                "filenames": [ops],
                                "regions": [[7, 14, 7, 16, 4, 0, 0, 0]],
                            },
                            *(
                                {
                                    "filenames": [name],
                                    "regions": [[1, 1, 1, 2, 1, 0, 0, 0]],
                                }
                                for name in other
                            ),
                        ],
                    }
                ]
            }
            self.assertEqual(
                {
                    "crates/tntmux-core/src/ops.rs": {
                        "lines": [2, 4],
                        "regions": [1, 2],
                        "hit": [1, 2],
                        "missed": [3, 4],
                    }
                },
                rust_coverage.files(export, root),
            )


if __name__ == "__main__":
    unittest.main()
