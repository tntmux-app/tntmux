"""The fixture recorder (scripts/programs/record_fixture.py): its tmux capture, and its checks of a scenario."""

import base64
import io
import importlib.util
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

fixture_path = (
    Path(__file__).resolve().parents[1] / "programs" / "record_fixture.py"
)
fixture_spec = importlib.util.spec_from_file_location(
    "record_fixture", fixture_path
)
record_fixture = importlib.util.module_from_spec(fixture_spec)
fixture_spec.loader.exec_module(record_fixture)
recipes = record_fixture.recipes


class CaptureTest(unittest.TestCase):
    def test_capture_closes_pipe_and_reads_one_snapshot_before_loading_flushed_bytes(
        self,
    ):
        tmux = Mock(return_value="4 1\nfirst\nlast\n")
        raw = b"\033[2Jfirst\r\nlast"
        run = Mock(side_effect=["", "done", base64.b64encode(raw)])
        record_fixture.start_capture(tmux, "fixture", "/tmp/fixture")
        with patch.object(record_fixture.time, "sleep"):
            capture = record_fixture.finish_capture(
                tmux, run, "fixture", "/tmp/fixture"
            )
        self.assertEqual(capture, (raw, ["first", "last", ""], [4, 1]))
        self.assertIn(
            "touch /tmp/fixture.done", tmux.call_args_list[0].args[-1]
        )
        self.assertEqual(
            tmux.call_args_list[1].args, ("send-keys", "-t", "fixture", "Enter")
        )
        self.assertEqual(
            tmux.call_args.args,
            (
                "pipe-pane",
                "-t",
                "fixture",
                ";",
                "display",
                "-p",
                "-t",
                "fixture",
                "#{cursor_x} #{cursor_y}",
                ";",
                "capture-pane",
                "-p",
                "-t",
                "fixture",
            ),
        )
        self.assertEqual(
            [call.args[0] for call in run.call_args_list],
            ["test -f /tmp/fixture.done && printf done"] * 2
            + ["base64 < /tmp/fixture"],
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory, "one.json")
            record_fixture.write_fixture(
                path,
                "pager",
                "view",
                40,
                24,
                "less",
                "fixture",
                [],
                {"input": None},
                capture,
                "590",
                "3.2a",
            )
            fixture = json.loads(path.read_text())
            self.assertEqual(
                (fixture["program"], fixture["command"], fixture["expect"]),
                ("pager", "less", {"input": None}),
            )
            self.assertEqual(
                (
                    fixture["schemaVersion"],
                    fixture["programVersion"],
                    fixture["tmuxVersion"],
                ),
                (1, "590", "3.2a"),
            )
            self.assertEqual(base64.b64decode(fixture["output"]), raw)
            self.assertEqual(list(Path(directory).iterdir()), [path])

    def test_malformed_scenario_values_fail_before_starting_a_recording(self):
        for steps in (
            '[{"text":3}]',
            '[{"paste":null}]',
            '[{"keys":"Left","repeat":false}]',
            '[{"text":"hi","repeat":2}]',
            '[{"keys":"i","text":"hi"}]',
        ):
            with self.subTest(steps=steps), self.assertRaises(ValueError):
                record_fixture.scenario(steps, '{"input":null}')
        for expect in (
            '{"tail":true}',
            '{"input":null,"tail":true}',
            '{"input":"hi","tail":"true"}',
            '{"copy":null}',
            '{"clipboard":false}',
        ):
            with self.subTest(expect=expect), self.assertRaises(ValueError):
                record_fixture.scenario("[]", expect)
        self.assertEqual(
            record_fixture.scenario(
                '[{"keys":"Left","repeat":2}]', '{"input":"ab","tail":true}'
            ),
            ([{"keys": "Left", "repeat": 2}], {"input": "ab", "tail": True}),
        )

    def test_program_version_keeps_the_upstream_release_from_each_banner(self):
        for banner, release in [
            ("less 590 (GNU regular expressions)", "590"),
            (
                "NVIM v0.12.6-dev+100.gabc\nBuild type: Release",
                "0.12.6-dev+100.gabc",
            ),
            ("VIM - Vi IMproved 9.0 (2022 Jun 28, compiled Nov 6 2026)", "9.0"),
            (
                "GNU bash, version 5.2.15(1)-release (x86_64-pc-linux-gnu)",
                "5.2.15(1)-release",
            ),
            ("2.1.319 (Claude Code)", "2.1.319"),
            ("GitHub Copilot CLI 1.0.115.", "1.0.115"),
        ]:
            with self.subTest(banner=banner):
                self.assertEqual(
                    release,
                    record_fixture.program_version(
                        Mock(return_value=banner), ["tool", "--version"]
                    ),
                )
        with self.assertRaisesRegex(ValueError, "reported no version"):
            record_fixture.program_version(
                Mock(return_value="unknown"), ["tool", "--version"]
            )

    def test_a_failed_version_probe_preserves_the_existing_fixture(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory, "less-view-40.json")
            out.write_text("previous capture")
            recording = Mock()
            recording.run.side_effect = subprocess.CalledProcessError(
                1, "less --version"
            )
            args = [
                "record_fixture",
                "--container",
                "fixture",
                "--program",
                "pager",
                "--scenario",
                "view",
                "--out",
                str(out),
                "--",
                "less",
                "long.txt",
            ]
            with (
                patch.object(
                    record_fixture, "Recording", return_value=recording
                ),
                patch.object(sys, "argv", args),
                patch.object(sys, "stderr", new_callable=io.StringIO) as errors,
            ):
                self.assertEqual(1, record_fixture.main())
            self.assertIn("pager", errors.getvalue())
            recording.tmux.assert_not_called()
            recording.close.assert_called_once()
            self.assertEqual("previous capture", out.read_text())

    def test_codex_copy_waits_for_the_answer_and_the_picker(self):
        sent, waits = [], []
        with patch.object(recipes.time, "sleep"):
            steps = recipes.play(
                "codex", "copy", sent.append, Mock(), waits.append
            )
        self.assertEqual(
            [
                {"text": "say"},
                {"text": " hello"},
                {"keys": "Enter"},
                {"keys": "/copy"},
                {"keys": "Enter"},
                {"keys": "Enter"},
            ],
            steps,
        )
        self.assertEqual(steps, sent)
        self.assertEqual([r"Done\.", r"/copy", r"enter copy"], waits)
        self.assertEqual(
            {"clipboard": recipes.ANSWER},
            recipes.expectation("codex", "copy", 40),
        )

    def test_named_shell_recipes_start_at_a_root_or_user_prompt(self):
        for program in ("bash", "zsh", "fish"):
            pattern = recipes.PROGRAMS[program]["ready"]
            for prompt in (
                "root@fixture:/#",
                "user@fixture:~$",
                "user%",
                "user> ",
            ):
                self.assertRegex(prompt, pattern)

    def test_an_animated_ready_screen_can_be_captured_by_a_named_recipe(self):
        def deadline(read, observe, *_):
            observe(read(1))
            raise TimeoutError()

        with patch.object(record_fixture, "wait_for", side_effect=deadline):
            record_fixture.settle(Mock(return_value="frame"), allow_redraw=True)
            with self.assertRaises(TimeoutError):
                record_fixture.settle(Mock(return_value="frame"))
