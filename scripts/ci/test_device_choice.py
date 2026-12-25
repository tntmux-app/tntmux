"""Which phone the device tests take (`scripts/android/device-choice.sh`), with a fake adb: lab.env's
default when it is attached, an explicit serial, the emulator, and a protected phone refused before
adb ever sees it."""

import os
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / "scripts/android/device-choice.sh"
PHONE, OTHER, KEPT = "PHONE0001", "OTHER0002", "KEPT0003"


class DeviceChoiceTest(unittest.TestCase):
    def setUp(self):
        self.directory = Path(tempfile.mkdtemp())
        self.addCleanup(
            subprocess.run, ["rm", "-rf", "--", str(self.directory)]
        )
        self.adb = self.directory / "adb"
        self.calls = self.directory / "calls"
        self.adb.write_text(
            f'#!/bin/sh\necho "$*" >>"{self.calls}"\n'
            f'printf "List of devices attached\\n{PHONE}\\tdevice\\n{OTHER}\\toffline\\n"\n'
        )
        self.adb.chmod(0o755)
        self.lab = self.directory / "lab.env"

    def choose(self, lab=None, defaults="1", **env):
        if lab is not None:
            self.lab.write_text(lab)
        clean = {
            k: v for k, v in os.environ.items() if not k.startswith("TNTMUX_")
        }
        script = 'source "$0" && tntmux_android_device_choice "$1" "$2" "$3"'
        return subprocess.run(
            [
                "bash",
                "-c",
                script,
                str(HELPER),
                str(self.lab),
                str(self.adb),
                defaults,
            ],
            env={**clean, **env},
            capture_output=True,
            text=True,
            timeout=30,
        )

    def adb_calls(self):
        return (
            self.calls.read_text().splitlines() if self.calls.exists() else []
        )

    def test_lab_env_default_when_attached_else_the_emulator(self):
        chosen = self.choose(
            f"# the phone to use by default\nTNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n"
        )
        self.assertEqual(
            (0, PHONE + "\n"), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        self.assertEqual(["devices"], self.adb_calls())
        for absent in (OTHER, "MISSING9"):  # listed but offline, or not listed
            with self.subTest(absent=absent):
                chosen = self.choose(
                    f"TNTMUX_ANDROID_DEFAULT_SERIAL={absent}\n"
                )
                self.assertEqual(
                    (0, ""), (chosen.returncode, chosen.stdout), chosen.stderr
                )

    def test_no_settings_and_coverage_modes_take_the_emulator(self):
        chosen = self.choose()
        self.assertEqual(
            (0, ""), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n", defaults="0"
        )
        self.assertEqual(
            (0, ""), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n",
            TNTMUX_ANDROID_SERIAL="emulator",
        )
        self.assertEqual(
            (0, ""), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        self.assertEqual([], self.adb_calls())

    def test_an_explicit_serial_and_the_environment_win(self):
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n",
            TNTMUX_ANDROID_SERIAL=OTHER,
        )
        self.assertEqual(
            (0, OTHER + "\n"), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        # Set in the environment, even empty, the variable wins over the file.
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={OTHER}\n",
            TNTMUX_ANDROID_DEFAULT_SERIAL=PHONE,
        )
        self.assertEqual(
            (0, PHONE + "\n"), (chosen.returncode, chosen.stdout), chosen.stderr
        )
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n",
            TNTMUX_ANDROID_DEFAULT_SERIAL="",
        )
        self.assertEqual(
            (0, ""), (chosen.returncode, chosen.stdout), chosen.stderr
        )

    def test_a_protected_phone_is_refused_before_adb_sees_it(self):
        lab = f"TNTMUX_ANDROID_PROTECTED_SERIALS=OTHER9,{KEPT}\n"
        chosen = self.choose(lab, TNTMUX_ANDROID_SERIAL=KEPT)
        self.assertEqual(1, chosen.returncode)
        self.assertIn(f"{KEPT} is protected", chosen.stderr)
        self.assertEqual("", chosen.stdout)
        self.assertEqual([], self.adb_calls())
        # An attached default that is also protected is refused too; a serial that only contains a
        # protected one is not.
        chosen = self.choose(
            f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\nTNTMUX_ANDROID_PROTECTED_SERIALS={PHONE}\n"
        )
        self.assertEqual(1, chosen.returncode, chosen.stdout)
        chosen = self.choose(lab, TNTMUX_ANDROID_SERIAL=KEPT + "X")
        self.assertEqual(
            (0, KEPT + "X\n"), (chosen.returncode, chosen.stdout), chosen.stderr
        )

    def test_the_environment_adds_protected_phones_and_never_drops_the_files(
        self,
    ):
        lab = f"TNTMUX_ANDROID_PROTECTED_SERIALS={KEPT}\n"
        for added in ("", OTHER, f"{OTHER},X1"):
            with self.subTest(added=added):
                chosen = self.choose(
                    lab,
                    TNTMUX_ANDROID_SERIAL=KEPT,
                    TNTMUX_ANDROID_PROTECTED_SERIALS=added,
                )
                self.assertEqual(1, chosen.returncode, chosen.stdout)
        chosen = self.choose(
            lab,
            TNTMUX_ANDROID_SERIAL=OTHER,
            TNTMUX_ANDROID_PROTECTED_SERIALS=OTHER,
        )
        self.assertEqual(1, chosen.returncode, chosen.stdout)
        chosen = self.choose(
            lab,
            TNTMUX_ANDROID_SERIAL=KEPT,
            TNTMUX_ANDROID_PROTECTED_SERIALS=f"{OTHER}, {KEPT}",
        )
        self.assertEqual(1, chosen.returncode, chosen.stdout)
        self.assertIn("not serials with commas", chosen.stderr)
        self.assertEqual([], self.adb_calls())

    def test_a_malformed_file_or_serial_stops_the_run(self):
        for lab, problem in (
            (
                f"TNTMUX_ANDROID_PROTECTED_SERIALS = {KEPT}\n",
                "not a NAME=value line",
            ),
            (
                f"export TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\n",
                "not a NAME=value line",
            ),
            (
                "TNTMUX_ANDROID_DEFAULT_SERIAL=$(touch pwned)\n",
                "not a NAME=value line",
            ),
            ("OTHER_NAME=1\n", "not a NAME=value line"),
            # A misspelt name would drop the protection: it stops the run instead.
            (
                f"TNTMUX_ANDROID_PROTECTED_SERIAL={KEPT}\n",
                "not a name it may set",
            ),
            # Past the line asked for, too.
            (
                f"TNTMUX_ANDROID_DEFAULT_SERIAL={PHONE}\nbroken\n",
                "not a NAME=value line",
            ),
        ):
            with self.subTest(lab=lab):
                chosen = self.choose(lab, TNTMUX_ANDROID_SERIAL=KEPT)
                self.assertEqual(1, chosen.returncode, chosen.stdout)
                self.assertIn(problem, chosen.stderr)
        self.assertFalse((Path.cwd() / "pwned").exists())
        for serial in ("bad serial", "a;b"):
            with self.subTest(serial=serial):
                chosen = self.choose(TNTMUX_ANDROID_SERIAL=serial)
                self.assertEqual(1, chosen.returncode, chosen.stdout)
                chosen = self.choose(TNTMUX_ANDROID_DEFAULT_SERIAL=serial)
                self.assertEqual(1, chosen.returncode, chosen.stdout)
        self.assertEqual([], self.adb_calls())


class ListedTest(unittest.TestCase):
    def test_a_serial_is_listed_only_whole(self):
        for listed, serial, expected in (
            ("A1,B2", "B2", 0),
            ("A1,B2", "A1", 0),
            ("A1", "A1", 0),
            ("A1,B2", "B", 1),
            ("", "A1", 1),
            ("A12", "A1", 1),
            ("A1", "*", 1),
        ):
            with self.subTest(listed=listed, serial=serial):
                result = subprocess.run(
                    [
                        "bash",
                        "-c",
                        'source "$0" && tntmux_android_listed "$1" "$2"',
                        str(HELPER),
                        listed,
                        serial,
                    ],
                    timeout=30,
                )
                self.assertEqual(expected, result.returncode)


class LabEnvTest(unittest.TestCase):
    def read(self, text, name, **env):
        with tempfile.NamedTemporaryFile("w", suffix=".env") as lab:
            lab.write(text)
            lab.flush()
            clean = {
                k: v
                for k, v in os.environ.items()
                if not k.startswith("TNTMUX_")
            }
            return subprocess.run(
                [
                    "bash",
                    "-c",
                    'source "$0" && tntmux_lab_env "$1" "$2"',
                    str(HELPER),
                    lab.name,
                    name,
                ],
                env={**clean, **env},
                capture_output=True,
                text=True,
                timeout=30,
            )

    def test_reads_one_variable_and_the_last_line_without_a_newline(self):
        text = "# comment\n\nTNTMUX_TEST_HOST=one\nTNTMUX_ANDROID_PROTECTED_SERIALS=two,three"
        self.assertEqual("one", self.read(text, "TNTMUX_TEST_HOST").stdout)
        self.assertEqual(
            "two,three",
            self.read(text, "TNTMUX_ANDROID_PROTECTED_SERIALS").stdout,
        )
        unset = self.read(text, "TNTMUX_ANDROID_LIVE_HOST_USER")
        self.assertEqual((0, ""), (unset.returncode, unset.stdout))
        self.assertEqual(
            "env",
            self.read(text, "TNTMUX_TEST_HOST", TNTMUX_TEST_HOST="env").stdout,
        )
        self.assertEqual(
            "", self.read(text, "TNTMUX_TEST_HOST", TNTMUX_TEST_HOST="").stdout
        )

    def test_the_example_documents_exactly_the_names_it_may_set(self):
        names = subprocess.run(
            [
                "bash",
                "-c",
                'source "$0" && printf "%s\\n" "${TNTMUX_LAB_NAMES[@]}"',
                str(HELPER),
            ],
            capture_output=True,
            text=True,
            timeout=30,
            check=True,
        ).stdout.split()
        example = [
            line.split("=", 1)[0]
            for line in (ROOT / "lab.env.example").read_text().splitlines()
            if line and not line.startswith("#")
        ]
        self.assertCountEqual(names, example)

    def test_the_repository_files_are_well_formed(self):
        for name in ("lab.env.example", "lab.env"):
            path = ROOT / name
            if path.is_file():  # a machine's own lab.env may be absent
                with self.subTest(name=name):
                    result = self.read(path.read_text(), "TNTMUX_TEST_HOST")
                    self.assertEqual(0, result.returncode, result.stderr)


if __name__ == "__main__":
    unittest.main()
