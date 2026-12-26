import contextlib
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import build_cache
import cargo_artifact
import gradle_run
import measure


class BuildReuseTests(unittest.TestCase):
    def setUp(self):
        # Synthetic build receipts belong to fixtures, not the enclosing CI run.
        isolation = patch.dict(
            os.environ, {"TNTMUX_CI_RUN_DIR": "", "GITHUB_STEP_SUMMARY": ""}
        )
        isolation.start()
        self.addCleanup(isolation.stop)

    def test_cache_storage_is_external_and_preserves_explicit_overrides(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.dict(os.environ, {}, clear=True),
        ):
            os.environ["XDG_CACHE_HOME"] = temp
            receipt = build_cache.configure(Path(temp))
            # Each checkout's own target, Cargo's default.
            self.assertNotIn("CARGO_TARGET_DIR", os.environ)
            self.assertEqual(
                str(Path(temp) / "tntmux/build-v1/downloads/jvm"),
                os.environ["TNTMUX_JVM_CACHE"],
            )
            self.assertEqual(
                receipt,
                json.loads((Path(temp) / "build-cache.json").read_text()),
            )
            os.environ["CARGO_TARGET_DIR"] = "relative-override"
            os.environ["TNTMUX_JVM_CACHE"] = "another-cache"
            build_cache.configure()
            self.assertEqual(
                "relative-override", os.environ["CARGO_TARGET_DIR"]
            )
            self.assertEqual("another-cache", os.environ["TNTMUX_JVM_CACHE"])

    def test_project_configuration_cache_is_external_checkout_scoped_and_respects_overrides(
        self,
    ):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.dict(os.environ, {}, clear=True),
        ):
            os.environ["XDG_CACHE_HOME"] = temp
            first = build_cache.gradle_project_cache()
            self.assertTrue(
                first.is_relative_to(
                    Path(temp) / "tntmux/build-v1/gradle-projects"
                )
            )
            self.assertEqual(first, build_cache.gradle_project_cache())
            with patch.object(
                build_cache, "ROOT", Path(temp) / "other-checkout"
            ):
                self.assertNotEqual(first, build_cache.gradle_project_cache())
            os.environ["TNTMUX_BUILD_CACHE"] = str(Path(temp) / "custom")
            self.assertTrue(
                build_cache.gradle_project_cache().is_relative_to(
                    Path(temp) / "custom"
                )
            )
            # The lint run (run-lint.sh) reads it here, and writes no receipt.
            os.environ["TNTMUX_CI_RUN_DIR"] = temp
            printed = subprocess.run(
                [
                    sys.executable,
                    str(Path(build_cache.__file__)),
                    "--print-project-cache",
                ],
                capture_output=True,
                text=True,
                check=True,
            ).stdout
            self.assertEqual(
                str(build_cache.gradle_project_cache()) + "\n", printed
            )
            self.assertFalse((Path(temp) / "build-cache.json").exists())

    def test_actions_mutable_build_state_is_separate_from_interactive_defaults(
        self,
    ):
        with tempfile.TemporaryDirectory() as temp:
            env = {"XDG_CACHE_HOME": temp}
            with patch.dict(os.environ, env, clear=True):
                interactive = build_cache.configure()
            with patch.dict(
                os.environ, dict(env, GITHUB_ACTIONS="true"), clear=True
            ):
                ci = build_cache.configure(Path(temp))
                self.assertNotIn("CARGO_TARGET_DIR", interactive["storage"])
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/cargo"),
                    os.environ["CARGO_TARGET_DIR"],
                )
                self.assertNotEqual(
                    interactive["gradle_user_home"],
                    os.environ["GRADLE_USER_HOME"],
                )
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/gradle"),
                    os.environ["GRADLE_USER_HOME"],
                )
                self.assertEqual("github-actions", ci["isolation"]["context"])
                self.assertEqual(
                    interactive["storage"]["TNTMUX_JVM_CACHE"],
                    os.environ["TNTMUX_JVM_CACHE"],
                )
                os.environ.update(
                    CARGO_TARGET_DIR="explicit-cargo",
                    GRADLE_USER_HOME="explicit-gradle",
                )
                build_cache.configure()
                self.assertEqual(
                    "explicit-cargo", os.environ["CARGO_TARGET_DIR"]
                )
                self.assertEqual(
                    "explicit-gradle", os.environ["GRADLE_USER_HOME"]
                )

    def test_ci_sibling_checkouts_use_separate_cargo_targets(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            workspace = root / "workspace"
            for name in ("feedback", "acceptance", "gboard-live", ""):
                checkout = workspace / name
                with (
                    self.subTest(checkout=checkout),
                    patch.object(build_cache, "ROOT", checkout),
                    patch.dict(
                        os.environ,
                        {
                            "GITHUB_ACTIONS": "true",
                            "GITHUB_WORKSPACE": str(workspace),
                            "TNTMUX_BUILD_CACHE": str(root / "cache"),
                        },
                        clear=True,
                    ),
                ):
                    build_cache.configure()
                    suffix = f"-{name}" if name else ""
                    self.assertEqual(
                        str(root / "cache/ci" / f"cargo{suffix}"),
                        os.environ["CARGO_TARGET_DIR"],
                    )

    def test_github_hosted_actions_leaves_cargo_target_dir_unset(self):
        with tempfile.TemporaryDirectory() as temp:
            base = {
                "XDG_CACHE_HOME": temp,
                "GITHUB_ACTIONS": "true",
                "RUNNER_ENVIRONMENT": "github-hosted",
            }
            with patch.dict(os.environ, base, clear=True):
                receipt = build_cache.configure(Path(temp))
                self.assertNotIn("CARGO_TARGET_DIR", os.environ)
                self.assertNotIn("CARGO_TARGET_DIR", receipt["storage"])
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/gradle"),
                    os.environ["GRADLE_USER_HOME"],
                )
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/gradle"),
                    receipt["storage"]["GRADLE_USER_HOME"],
                )
                os.environ["CARGO_TARGET_DIR"] = "explicit-hosted-cargo"
                override = build_cache.configure()
                self.assertEqual(
                    "explicit-hosted-cargo", os.environ["CARGO_TARGET_DIR"]
                )
                self.assertNotIn("CARGO_TARGET_DIR", override["storage"])
            with patch.dict(
                os.environ,
                dict(base, RUNNER_ENVIRONMENT="self-hosted"),
                clear=True,
            ):
                self_hosted = build_cache.configure()
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/cargo"),
                    os.environ["CARGO_TARGET_DIR"],
                )
                self.assertEqual(
                    str(Path(temp) / "tntmux/build-v1/ci/cargo"),
                    self_hosted["storage"]["CARGO_TARGET_DIR"],
                )

    def test_cleanup_keeps_gradle_and_termlib_caches_for_runner_checkouts(self):
        cleanup = runpy.run_path(
            str(build_cache.ROOT / "scripts/dev/cleanup.py")
        )
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            workspace = root / ".ci/runner/version/_work/tntmux/tntmux"
            for checkout in (root, workspace / "feedback", workspace / "dco"):
                checkout.mkdir(parents=True, exist_ok=True)
                subprocess.run(
                    ["git", "init", "-q", checkout], check=True, timeout=10
                )
            (workspace / "ordinary-directory").mkdir()
            keys = cleanup["live_checkout_keys"](root)
            self.assertEqual(
                {
                    hashlib.sha256(str(path).encode()).hexdigest()[:16]
                    for path in (
                        root,
                        workspace,
                        workspace / "feedback",
                        workspace / "dco",
                    )
                },
                keys,
            )

    def test_real_cargo_paths_freshness_and_invalidation(self):
        # Real Cargo/rustc, no registry dependencies, no app test build.
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "src").mkdir()
            (root / "Cargo.toml").write_text(
                '[package]\nname="fixture"\nversion="0.0.0"\nedition="2024"\n'
            )
            # The repository's toolchain: rustup may have no default outside the checkout.
            shutil.copy(build_cache.ROOT / "rust-toolchain.toml", root)
            source = root / "src/main.rs"
            source.write_text('fn main() { println!("first"); }\n')
            env = dict(
                os.environ,
                CARGO_TARGET_DIR="relative-output",
                TNTMUX_CI_RUN_DIR=temp,
            )
            env.pop("CARGO_BUILD_TARGET", None)
            subprocess.run(
                ["cargo", "generate-lockfile", "--offline"],
                cwd=root,
                env=env,
                check=True,
                capture_output=True,
            )
            with (
                patch.object(cargo_artifact, "ROOT", root),
                patch.dict(os.environ, env, clear=True),
            ):

                def build(fresh):
                    result = cargo_artifact.build("fixture", "fixture", "bin")
                    receipt = max(
                        root.glob("cargo-*.json"),
                        key=lambda p: p.stat().st_mtime_ns,
                    )
                    data = json.loads(receipt.read_text())
                    self.assertTrue(data["complete"])
                    self.assertEqual(fresh, data["fresh_artifacts"] == 1)
                    self.assertEqual(
                        root / "relative-output/debug/fixture", result
                    )
                    return result

                binary = build(False)
                build(True)
                with patch.object(
                    cargo_artifact,
                    "select",
                    side_effect=ValueError("missing artifact"),
                ):
                    with self.assertRaisesRegex(ValueError, "missing artifact"):
                        cargo_artifact.build("fixture", "fixture", "bin")
                receipt = max(
                    root.glob("cargo-*.json"),
                    key=lambda p: p.stat().st_mtime_ns,
                )
                self.assertFalse(json.loads(receipt.read_text())["complete"])
                source.write_text('fn main() { println!("changed"); }\n')
                build(False)
                self.assertEqual(
                    "changed",
                    subprocess.check_output([binary], text=True).strip(),
                )
                os.environ["RUSTFLAGS"] = "-C opt-level=1"
                build(False)
                build(True)
                binary.unlink()
                # Cargo can reconstruct this link from its still-valid deps
                # artifact without rustc. Require a real output, not a rebuild.
                self.assertTrue(build(True).is_file())
                for path in (root / "relative-output/debug/deps").glob(
                    "fixture-*"
                ):
                    path.unlink()
                build(False)
                os.environ["CARGO_TARGET_DIR"] = str(root / "absolute-output")
                self.assertEqual(
                    root / "absolute-output/release/fixture",
                    cargo_artifact.build(
                        "fixture", "fixture", "bin", profile="release"
                    ),
                )
                source.write_text("not valid rust\n")
                with self.assertRaises(subprocess.CalledProcessError):
                    cargo_artifact.build("fixture", "fixture", "bin")
                receipt = max(
                    root.glob("cargo-*.json"),
                    key=lambda p: p.stat().st_mtime_ns,
                )
                self.assertFalse(json.loads(receipt.read_text())["complete"])
                source.write_text("fn main() {}\n")
                with (root / "Cargo.toml").open("a") as manifest:
                    manifest.write(
                        '[lib]\ncrate-type=["cdylib","rlib"]\n[features]\nbindgen=[]\n'
                        '[[bin]]\nname="uniffi-bindgen"\npath="src/main.rs"\n'
                    )
                (root / "src/lib.rs").write_text(
                    "pub fn fixture() -> i32 { 7 }\n"
                )
                artifacts = cargo_artifact.build(
                    "fixture", "fixture", "bindings"
                )
                self.assertTrue(Path(artifacts["library"]).is_file())
                self.assertTrue(Path(artifacts["binary"]).is_file())

    def test_artifact_selection_handles_platform_and_target_paths(self):
        with tempfile.TemporaryDirectory() as temp:
            for suffix in (".so", ".dylib", ".dll"):
                library = Path(temp) / ("cross/custom/libexample" + suffix)
                library.parent.mkdir(parents=True, exist_ok=True)
                library.touch()
                message = {
                    "reason": "compiler-artifact",
                    "package_id": "example",
                    "target": {
                        "name": "example",
                        "kind": ["cdylib", "rlib"],
                        "crate_types": ["cdylib", "rlib"],
                    },
                    "filenames": [
                        str(library),
                        str(library.with_suffix(".rlib")),
                    ],
                }
                self.assertEqual(
                    library,
                    cargo_artifact.select(
                        [message], "example", "example", "cdylib"
                    ),
                )
                with self.assertRaises(ValueError):
                    cargo_artifact.select(
                        [message, message], "example", "example", "cdylib"
                    )
                library.unlink()
                with self.assertRaises(ValueError):
                    cargo_artifact.select(
                        [message], "example", "example", "cdylib"
                    )

    def test_gradle_outcomes_preserve_cache_status_and_command_failure(self):
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(
                7, gradle_run.run([sys.executable, "-c", "raise SystemExit(7)"])
            )
        task = ":app:testCoverageUnitTest"
        for outcome in (
            "FROM-CACHE",
            "UP-TO-DATE",
            "SKIPPED",
            "NO-SOURCE",
            "FAILED",
        ):
            self.assertEqual(
                (task, outcome),
                gradle_run.task_outcome(f"> Task {task} {outcome}\n"),
            )
        self.assertEqual(
            (task, "EXECUTED"), gradle_run.task_outcome(f"> Task {task}\n")
        )
        self.assertIsNone(gradle_run.task_outcome("BUILD SUCCESSFUL\n"))

    def test_shell_retains_download_lock_after_python_acquirer_exits(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "cache.lock"
            command = (
                'exec 9>"$1"; python3 -c "import fcntl; fcntl.flock(9, fcntl.LOCK_EX)"; '
                'printf "ready\\n"; read -r release'
            )
            with subprocess.Popen(
                ["bash", "-ec", command, "fixture", str(path)],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                text=True,
            ) as process:
                self.assertEqual("ready\n", process.stdout.readline())
                with path.open("a") as contender:
                    with self.assertRaises(BlockingIOError):
                        fcntl.flock(contender, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    process.communicate("release\n", timeout=5)
                    self.assertEqual(0, process.returncode)
                    fcntl.flock(contender, fcntl.LOCK_EX | fcntl.LOCK_NB)

    @unittest.skipUnless(
        hasattr(os, "sched_getaffinity"), "Linux's CPU allocation (CI runs it)"
    )
    def test_summary_rejects_incomplete_build_receipt(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.object(measure, "state_root", return_value=Path(temp)),
            contextlib.redirect_stdout(io.StringIO()),
        ):
            directory = measure.initialize(None)
            self.assertEqual(
                0,
                measure.run_phase(
                    directory, "fixture", [sys.executable, "-c", "pass"]
                ),
            )
            measure.write_json(
                directory / "cargo-fixture.json",
                {
                    "complete": False,
                    "fresh_artifacts": 0,
                    "rebuilt_artifacts": 0,
                },
            )
            self.assertEqual(1, measure.summarize(directory))
            self.assertIn(
                "incomplete build receipt: cargo",
                json.loads((directory / "summary.json").read_text())["errors"],
            )


if __name__ == "__main__":
    unittest.main()
