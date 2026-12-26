"""`scripts/android/sign-release.py` against a stub gh and a throwaway key. The JDK and apksigner are real.

Needs JAVA_HOME, and an Android SDK at ANDROID_HOME with build-tools 37.0.0's
`apksigner.jar` and aapt2, and platform 37.2's `android.jar` for the fixture APK. TNTMUX_SIGN_TEST_APK names
a prebuilt unsigned APK instead, where aapt2 can't run (the signing Mac, running Python 3.9). Python 3.9.
"""

import ast
import hashlib
import importlib.util
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = "scripts/android/sign-release.py"
PINS = "scripts/toolchain/pins.py"
CATALOG = "android/gradle/libs.versions.toml"
TAG = "v0.2.0"
UNSIGNED = "tntmux-0.2.0-unsigned.apk"
SIGNED = "tntmux-0.2.0.apk"
MAPPING = "tntmux-0.2.0-mapping.txt"
NATIVE_SYMBOLS = "tntmux-0.2.0-native-debug-symbols.zip"
MARKER = "<!-- signing -->"
COMMIT = "0123456789abcdef0123456789abcdef01234567"
WRITES = ("release upload", "release edit", "release delete-asset")

# One release, kept in $STUB (tag, draft, commit, body, assets/); each call is logged to $STUB/log, and the
# call STUB_FAIL names (`release edit`, say) fails.
GH = r"""#!/usr/bin/env bash
set -eu
echo "$*" >> "$STUB/log"
call="$1 ${2:-}"
if [ "${STUB_FAIL:-}" = "$call" ]; then echo "stub: $call fails" >&2; exit 1; fi
case "$call" in
    "release "*) [ "$3" = "$(cat "$STUB/tag")" ] || { echo "release not found" >&2; exit 1; } ;;
esac
case "$call" in
    "auth status") ;;
    "release view")
        case "$5" in
            isDraft) cat "$STUB/draft" ;;
            targetCommitish) cat "$STUB/commit" ;;
            assets) ls "$STUB/assets" ;;
            body) cat "$STUB/body" ;;
            url) echo "https://github.com/example/tntmux/releases/tag/untagged-1" ;;
            *) exit 3 ;;
        esac ;;
    "release download") cp "$STUB/assets/$5" "$7/" ;;
    "release upload")
        if [ -e "$STUB/assets/$(basename "$4")" ] && [ "${5:-}" != --clobber ]; then exit 1; fi
        cp "$4" "$STUB/assets/" ;;
    "release edit") cp "$5" "$STUB/body" ;;
    "release delete-asset") rm "$STUB/assets/$4" ;;
    *) echo "stub: unexpected gh $*" >&2; exit 3 ;;
esac
"""

# Pins for tiny stand-in archives, which a fake curl serves from $SERVE, logging each URL to $SERVE/log.
FAKE_PINS = r"""import os
from pathlib import Path

_SERVE = Path(os.environ["SERVE"])


def _sha(name):
    path = _SERVE / f"{name}.sha256"
    return path.read_text(encoding="utf-8").strip() if path.is_file() else ""


ARCHIVE_PINS = {
    "jdk-mac": {
        "url": "https://downloads.example/jdk-mac.tar.gz",
        "sha256": _sha("jdk-mac"),
        "file": "jdk-mac.tar.gz",
        "top": "jdk-21",
        "path": "jdk-mac",
        "version": "21.0.12.1+1",
    },
    "gh-mac": {
        "url": "https://downloads.example/gh-mac.zip",
        "sha256": _sha("gh-mac"),
        "file": "gh-mac.zip",
        "top": "gh_2",
        "path": "gh-mac",
        "version": "2.103.3",
    },
    "build-tools": {
        "url": "https://downloads.example/build-tools.zip",
        "sha256": _sha("build-tools"),
        "file": "build-tools.zip",
        "top": "android-37.0",
        "path": "build-tools",
        "version": "",
    },
}
"""
CURL = r"""#!/usr/bin/env bash
out=
while [ $# -gt 1 ]; do
    if [ "$1" = -o ]; then out=$2; shift; fi
    shift
done
echo "$1" >> "$SERVE/log"
cp "$SERVE/${1##*/}" "$out"
"""
JAVA = "#!/bin/sh\necho 'OpenJDK Runtime Environment Temurin-{0} (build {0}-LTS)' >&2\n"
GH_TOOL = '#!/bin/sh\ncase "$1" in --version) echo "gh version {0} (2026-10-26)" ;; esac\n'

MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.signfixture"
    android:versionCode="1001" android:versionName="0.2.0">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
    <application android:label="fixture"/>
</manifest>
"""


def sh(*args, **kwargs):
    return subprocess.run(
        args, check=True, capture_output=True, text=True, timeout=120, **kwargs
    ).stdout


def pin(field, name):
    spec = importlib.util.spec_from_file_location("test_pins", ROOT / PINS)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.ARCHIVE_PINS[name][field]


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


class SignReleaseTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        root = Path(cls.temp.name)
        cls.jdk = Path(os.environ["JAVA_HOME"])
        sdk = Path(os.environ["ANDROID_HOME"])
        build_tools = sdk / pin("path", "build-tools").removeprefix(
            "android-sdk/"
        )
        platform = sdk / pin("path", "platform").removeprefix("android-sdk/")
        cls.jar = build_tools / "lib/apksigner.jar"
        assert cls.jar.is_file(), f"no apksigner at {cls.jar}"
        cls.key = cls.make_key(root / "key")
        cls.other = cls.make_key(root / "other")
        out = sh(
            str(cls.jdk / "bin/keytool"),
            "-list",
            "-v",
            "-keystore",
            str(cls.key / "release.jks"),
            "-storepass:file",
            str(cls.key / "password"),
            "-alias",
            "tntmux",
        )
        cls.cert = re.search(
            r"SHA256: ((?:[0-9A-F]{2}:){31}[0-9A-F]{2})", out
        ).group(1)
        cls.digest = cls.cert.replace(":", "").lower()
        apk = os.environ.get("TNTMUX_SIGN_TEST_APK")
        if not apk:
            (root / "AndroidManifest.xml").write_text(MANIFEST)
            apk = root / "fixture.apk"
            sh(
                str(build_tools / "aapt2"),
                "link",
                "-o",
                str(apk),
                "--manifest",
                str(root / "AndroidManifest.xml"),
                "-I",
                str(platform / "android.jar"),
            )
        cls.apk = Path(apk).read_bytes()

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    @classmethod
    def make_key(cls, directory):
        directory.mkdir()
        (directory / "password").write_text("throwaway-test-password\n")
        sh(
            str(cls.jdk / "bin/keytool"),
            "-genkeypair",
            "-keystore",
            str(directory / "release.jks"),
            "-storetype",
            "PKCS12",
            "-alias",
            "tntmux",
            "-keyalg",
            "RSA",
            "-keysize",
            "2048",
            "-validity",
            "2",
            "-dname",
            "CN=throwaway",
            "-storepass:file",
            str(directory / "password"),
            "-keypass:file",
            str(directory / "password"),
        )
        return directory

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir)
        # The checkout: the script, its pins, and a `releasing.md` recording the throwaway key.
        self.tree = self.dir / "tree"
        for name in (SCRIPT, PINS, CATALOG):
            (self.tree / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, self.tree / name)
        (self.tree / "docs").mkdir()
        (self.tree / "docs/releasing.md").write_text(
            f"# Releasing\n\nThe key's fingerprint:\n\n```\n{self.cert}\n```\n"
        )
        # The tools, as an earlier run left them: this JDK, this apksigner, and the stub gh.
        self.tools = self.dir / "tools"
        (self.tools / ".stamps").mkdir(parents=True)
        (self.tools / "jdk-mac/Contents").mkdir(parents=True)
        (self.tools / "jdk-mac/Contents/Home").symlink_to(self.jdk)
        (self.tools / "gh-mac/bin").mkdir(parents=True)
        (self.tools / "gh-mac/bin/gh").write_text(GH)
        (self.tools / "gh-mac/bin/gh").chmod(0o755)
        (self.tools / "apksigner.jar").symlink_to(self.jar)
        for name in ("jdk-mac", "gh-mac", "build-tools"):
            (self.tools / ".stamps" / name).write_text(
                pin("sha256", name) + "\n"
            )
        # The draft, as draft-release.py makes it.
        self.stub = self.dir / "stub"
        (self.stub / "assets").mkdir(parents=True)
        (self.stub / "tag").write_text(TAG + "\n")
        (self.stub / "draft").write_text("true\n")
        (self.stub / "commit").write_text(COMMIT + "\n")
        (self.stub / "assets" / UNSIGNED).write_bytes(self.apk)
        (self.stub / "assets/THIRD_PARTY_NOTICES.txt").write_text("notices\n")
        (self.stub / "assets" / MAPPING).write_text("# compiler: R8\n")
        (self.stub / "assets" / NATIVE_SYMBOLS).write_bytes(
            b"PK\x05\x06" + b"\x00" * 18
        )
        (self.stub / "log").write_text("")
        self.notes = "What changed.\n\n- A list, with `code`.\n"
        (self.stub / "body").write_text(
            f"{self.notes}\n{MARKER}\n---\n\n"
            f"- Unsigned APK SHA-256: `{sha256(self.stub / 'assets' / UNSIGNED)}`. Not yet signed: sign it with "
            f"`scripts/android/sign-release.py {TAG}` before publishing.\n"
            "- Version code: 1001\n"
            "- THIRD_PARTY_NOTICES.txt lists the third-party software in the APK, with its licenses.\n"
            f"- Built from `{COMMIT}`. Install over an earlier TNTmux release to keep your hosts and tiles.\n"
        )

    def run_script(self, *args, answer="y\n", key=None, **env):
        environment = dict(
            os.environ,
            TNTMUX_RELEASE_KEY_DIR=str(key or self.key),
            TNTMUX_SIGNING_TOOLS=str(self.tools),
            STUB=str(self.stub),
            TMPDIR=str(self.dir),
        )
        environment.pop("STUB_FAIL", None)
        environment.update(env)
        return subprocess.run(
            [str(self.tree / SCRIPT), *args],
            input=answer,
            capture_output=True,
            text=True,
            env=environment,
            timeout=180,
        )

    def bin(self, name, text):
        """A stand-in for a command, found before the real one."""
        directory = self.dir / "bin"
        directory.mkdir(exist_ok=True)
        (directory / name).write_text(text)
        (directory / name).chmod(0o755)
        return {"PATH": f"{directory}{os.pathsep}{os.environ['PATH']}"}

    def serve(self, jdk=None, gh=None, jdk_version="21.0.12.1+1"):
        """Stand-in archives for --tools, pinned by their SHA-256, on a fake Mac behind a fake curl."""
        self.serving = self.dir / "serve"
        self.serving.mkdir()
        (self.serving / "log").write_text("")
        (self.tree / PINS).write_text(FAKE_PINS)
        shutil.rmtree(self.tools)

        def archive(name, data):
            (self.serving / name).write_bytes(data)
            (self.serving / (name.split(".")[0] + ".sha256")).write_text(
                hashlib.sha256(data).hexdigest() + "\n"
            )

        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz") as tar:
            for path, text in jdk or [
                ("jdk-21/Contents/Home/bin/java", JAVA.format(jdk_version))
            ]:
                info = tarfile.TarInfo(path)
                info.size, info.mode = len(text), 0o755
                tar.addfile(info, io.BytesIO(text.encode()))
        archive("jdk-mac.tar.gz", buffer.getvalue())
        for name, entries in (
            ("gh-mac.zip", gh or [("gh_2/bin/gh", GH_TOOL.format("2.103.3"))]),
            ("build-tools.zip", [("android-37.0/lib/apksigner.jar", "a jar")]),
        ):
            buffer = io.BytesIO()
            with zipfile.ZipFile(buffer, "w") as archive_file:
                for path, text in entries:
                    info = zipfile.ZipInfo(path)
                    info.external_attr = 0o755 << 16
                    archive_file.writestr(info, text)
            archive(name, buffer.getvalue())
        env = self.bin(
            "uname",
            '#!/bin/sh\ncase "$1" in -s) echo Darwin ;; -m) echo arm64 ;; esac\n',
        )
        self.bin("curl", CURL)
        return dict(env, SERVE=str(self.serving))

    def fetched(self):
        return (self.serving / "log").read_text().splitlines()

    def assertNothingInstalled(self):
        self.assertEqual(
            sorted(p.name for p in self.tools.iterdir()),
            [".downloads", ".stamps"],
        )
        self.assertEqual(list((self.tools / ".stamps").iterdir()), [])
        self.assertEqual(
            [
                p.name
                for p in (self.tools / ".downloads").iterdir()
                if ".tmp." in p.name
            ],
            [],
        )

    def calls(self):
        return (self.stub / "log").read_text().splitlines()

    def writes(self):
        return [c for c in self.calls() if c.startswith(WRITES)]

    def assets(self):
        return sorted(p.name for p in (self.stub / "assets").iterdir())

    def assertRefused(self, result, message):
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertIn(message, result.stderr)
        self.assertEqual(self.writes(), [])
        self.assertEqual(
            self.assets(),
            sorted(
                ["THIRD_PARTY_NOTICES.txt", MAPPING, NATIVE_SYMBOLS, UNSIGNED]
            ),
        )

    def assertSigned(self):
        self.assertEqual(
            self.assets(),
            sorted(
                ["THIRD_PARTY_NOTICES.txt", MAPPING, NATIVE_SYMBOLS, SIGNED]
            ),
        )
        apk = self.stub / "assets" / SIGNED
        out = sh(
            str(self.jdk / "bin/java"),
            "-jar",
            str(self.jar),
            "verify",
            "--print-certs",
            str(apk),
        )
        self.assertEqual(
            set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", out)),
            {self.digest},
        )
        body = (self.stub / "body").read_text()
        notes, trailer = body.split(f"\n{MARKER}\n")
        self.assertEqual(notes, self.notes)
        self.assertNotIn("Unsigned", trailer)
        self.assertIn(
            f"- APK SHA-256: `{sha256(apk)}`\n- Signing certificate SHA-256: `{self.cert}`\n",
            trailer,
        )
        self.assertIn("- Version code: 1001\n", trailer)
        self.assertIn(f"- Built from `{COMMIT}`", trailer)

    def test_signs_the_draft_then_replaces_its_apk_and_trailer(self):
        result = self.run_script(TAG)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertSigned()
        # The signed APK is up before the notes change, and the unsigned one goes last.
        self.assertEqual(
            [c.split()[1] for c in self.writes()],
            ["upload", "edit", "delete-asset"],
        )
        self.assertIn(
            "https://github.com/example/tntmux/releases/tag/untagged-1 (v0.2.0), versionCode 1001, built from "
            + COMMIT,
            result.stderr,
        )

    def test_refuses_an_apk_other_than_the_one_the_notes_record(self):
        with open(self.stub / "assets" / UNSIGNED, "ab") as apk:
            apk.write(b"\0")
        self.assertRefused(
            self.run_script(TAG),
            "SHA-256 is not the one the draft's notes record",
        )

    def test_refuses_a_key_releasing_md_does_not_record(self):
        result = self.run_script(TAG, key=self.other)
        self.assertRefused(
            result, "is not the release key docs/releasing.md records"
        )
        self.assertEqual(self.calls(), [])

    def test_refuses_a_published_release(self):
        (self.stub / "draft").write_text("false\n")
        self.assertRefused(
            self.run_script(TAG), "is published; only a draft is signed"
        )

    def test_refuses_a_draft_it_signed_already(self):
        self.assertEqual(self.run_script(TAG).returncode, 0)
        (self.stub / "log").write_text("")
        result = self.run_script(TAG)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("signed already", result.stderr)
        self.assertEqual(self.writes(), [])
        self.assertSigned()

    def test_signs_nothing_unless_told_yes(self):
        for answer in ("n\n", ""):
            self.assertRefused(
                self.run_script(TAG, answer=answer), "stopped; nothing changed"
            )

    def test_a_dry_run_signs_and_checks_but_changes_nothing(self):
        result = self.run_script("--dry-run", TAG, answer="")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("is signed by the release key", result.stderr)
        self.assertEqual(self.writes(), [])
        self.assertEqual(
            self.assets(),
            sorted(
                ["THIRD_PARTY_NOTICES.txt", MAPPING, NATIVE_SYMBOLS, UNSIGNED]
            ),
        )

    def test_a_rerun_finishes_a_run_stopped_before_the_notes(self):
        stopped = self.run_script(TAG, STUB_FAIL="release edit")
        self.assertNotEqual(stopped.returncode, 0)
        self.assertEqual(
            self.assets(),
            sorted(
                [
                    "THIRD_PARTY_NOTICES.txt",
                    MAPPING,
                    NATIVE_SYMBOLS,
                    SIGNED,
                    UNSIGNED,
                ]
            ),
        )
        result = self.run_script(TAG)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertSigned()

    def test_a_rerun_finishes_a_run_stopped_before_deleting_the_unsigned_apk(
        self,
    ):
        stopped = self.run_script(TAG, STUB_FAIL="release delete-asset")
        self.assertNotEqual(stopped.returncode, 0)
        self.assertEqual(
            self.assets(),
            sorted(
                [
                    "THIRD_PARTY_NOTICES.txt",
                    MAPPING,
                    NATIVE_SYMBOLS,
                    SIGNED,
                    UNSIGNED,
                ]
            ),
        )
        (self.stub / "log").write_text("")
        result = self.run_script(TAG)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertSigned()
        # It checks the signed APK that's there, and only deletes the unsigned one.
        self.assertEqual(
            [c.split()[1] for c in self.writes()], ["delete-asset"]
        )

    def test_installs_nothing_on_a_platform_with_no_pin(self):
        shutil.rmtree(self.tools)
        result = self.run_script(
            "--tools",
            **self.bin(
                "uname",
                '#!/bin/sh\ncase "$1" in -s) echo Linux ;; -m) echo x86_64 ;; esac\n',
            ),
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(
            "jdk-mac is pinned for macOS on Apple silicon only, not Linux x86_64",
            result.stderr,
        )
        self.assertEqual(list((self.tools / ".downloads").iterdir()), [])

    def test_installs_each_tool_from_its_pin_once(self):
        env = self.serve()
        result = self.run_script("--tools", **env)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            self.fetched(),
            [
                "https://downloads.example/jdk-mac.tar.gz",
                "https://downloads.example/gh-mac.zip",
                "https://downloads.example/build-tools.zip",
            ],
        )
        self.assertTrue(
            (self.tools / "jdk-mac/Contents/Home/bin/java").is_file()
        )
        self.assertTrue((self.tools / "gh-mac/bin/gh").is_file())
        self.assertEqual((self.tools / "apksigner.jar").read_text(), "a jar")
        for name in ("jdk-mac", "gh-mac", "build-tools"):
            self.assertEqual(
                (self.tools / ".stamps" / name).read_text().strip(),
                (self.serving / f"{name}.sha256").read_text().strip(),
            )
        self.assertIn("gh is signed in", result.stderr)
        # The stamps match the pins: nothing is fetched again.
        self.assertEqual(self.run_script("--tools", **env).returncode, 0)
        self.assertEqual(len(self.fetched()), 3)

    def test_refuses_a_download_other_than_its_pin(self):
        env = self.serve()
        (self.serving / "jdk-mac.tar.gz").write_bytes(b"something else")
        result = self.run_script("--tools", **env)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(
            "SHA-256 mismatch for jdk-mac (download removed; refusing)",
            result.stderr,
        )
        self.assertNothingInstalled()
        self.assertEqual(list((self.tools / ".downloads").iterdir()), [])

    def test_refuses_an_archive_with_entries_outside_its_directory(self):
        for entry in ("elsewhere/java", "jdk-21/../../escape", "/etc/escape"):
            with self.subTest(entry):
                if (self.dir / "serve").exists():
                    shutil.rmtree(self.dir / "serve")
                    self.tools.mkdir(exist_ok=True)
                env = self.serve(
                    jdk=[
                        (
                            "jdk-21/Contents/Home/bin/java",
                            JAVA.format("21.0.12.1+1"),
                        ),
                        (entry, "x"),
                    ]
                )
                result = self.run_script("--tools", **env)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn(
                    "jdk-mac: archive entries outside 'jdk-21'", result.stderr
                )
                self.assertNothingInstalled()

    def test_refuses_a_tool_at_another_version(self):
        result = self.run_script(
            "--tools", **self.serve(jdk_version="21.0.13+1")
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("is not 21.0.12.1+1", result.stderr)
        self.assertNothingInstalled()

    def test_refuses_a_signed_apk_whose_signer_is_another_key(self):
        # A run stopped before deleting the unsigned APK, but the APK it left is another key's.
        signed = self.stub / "assets" / SIGNED
        sh(
            str(self.jdk / "bin/java"),
            "-jar",
            str(self.jar),
            "sign",
            "--ks",
            str(self.other / "release.jks"),
            "--ks-pass",
            f"file:{self.other / 'password'}",
            "--out",
            str(signed),
            str(self.stub / "assets" / UNSIGNED),
        )
        body = (self.stub / "body").read_text()
        (self.stub / "body").write_text(
            re.sub(
                r"- Unsigned APK SHA-256: .*",
                f"- APK SHA-256: `{sha256(signed)}`",
                body,
            )
        )
        result = self.run_script(TAG)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("is not signed by the release key alone", result.stderr)
        self.assertEqual(self.writes(), [])

    def test_refuses_notes_without_one_unsigned_apk_in_their_trailer(self):
        body = (self.stub / "body").read_text()
        line = re.search(r"- Unsigned APK SHA-256: .*\n", body).group(0)
        for notes, message in (
            (
                body.replace(MARKER, "<!-- other -->"),
                "notes have no signing trailer",
            ),
            (
                body.replace(line, line + line),
                "names more than one unsigned APK",
            ),
        ):
            with self.subTest(message):
                (self.stub / "body").write_text(notes)
                self.assertRefused(self.run_script(TAG), message)

    def test_version_sh_reads_one_x_y_z_version(self):
        def name(properties):
            (self.dir / "version.properties").write_text(properties)
            return subprocess.run(
                [
                    "bash",
                    "-c",
                    '. "$1"; tntmux_version_name "$2"',
                    "-",
                    str(ROOT / "scripts/android/version.sh"),
                    str(self.dir),
                ],
                capture_output=True,
                text=True,
                timeout=30,
            )

        self.assertEqual(name("# next\nversionName=0.2.0\n").stdout, "0.2.0\n")
        for wrong in (
            "versionName=0.2\n",
            "versionName=0.2.0\nversionName=0.3.0\n",
            "version=0.2.0\n",
            "versionName=0.2.0-rc1\n",
        ):
            with self.subTest(wrong):
                self.assertNotEqual(name(wrong).returncode, 0)
        real = subprocess.run(
            [
                "bash",
                "-c",
                '. "$1"; tntmux_version_name "$2"',
                "-",
                str(ROOT / "scripts/android/version.sh"),
                str(ROOT),
            ],
            capture_output=True,
            text=True,
        )
        self.assertRegex(real.stdout, r"^\d+\.\d+\.\d+\n$", real.stderr)

    def test_releasing_md_records_one_fingerprint(self):
        lines = (ROOT / "docs/releasing.md").read_text().splitlines()
        self.assertEqual(
            len(
                [
                    line
                    for line in lines
                    if re.fullmatch(r"([0-9A-F]{2}:){31}[0-9A-F]{2}", line)
                ]
            ),
            1,
        )

    def test_distribution_passes_the_validated_name_with_its_code(self):
        build = "scripts/android/build-apk.py"
        for name in (
            build,
            "scripts/android/version.sh",
        ):
            (self.tree / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / name, self.tree / name)
        (self.tree / "scripts/ci").mkdir(parents=True, exist_ok=True)
        (self.tree / "scripts/ci/policy.py").touch()
        # Java properties allow the second spelling to overwrite the release name.
        (self.tree / "version.properties").write_text(
            "versionName=0.2.0\n\tversionName=0.2.1\n"
        )
        wrapper = self.tree / "android/gradlew"
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            'printf "%s\\n" "$@" > ../gradle-arguments\n'
            "mkdir -p app/build/outputs/apk/release\n"
            "touch app/build/outputs/apk/release/app-release-unsigned.apk\n"
        )
        wrapper.chmod(0o755)
        environment = dict(
            os.environ,
            GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_NOSYSTEM="1",
            TNTMUX_CI_RUN_DIR="",
        )
        git = [
            "git",
            "-C",
            str(self.tree),
            "-c",
            "user.name=Release Fixture",
            "-c",
            "user.email=test@example.org",
            "-c",
            "core.hooksPath=/dev/null",
            "-c",
            "commit.gpgsign=false",
        ]
        sh(*git, "init", "-q", "-b", "main", env=environment)
        sh(*git, "add", ".", env=environment)
        sh(*git, "commit", "-qm", "Release fixture", env=environment)
        sh(*git, "remote", "add", "origin", ".", env=environment)
        result = subprocess.run(
            [str(self.tree / build), "--distribution"],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        arguments = (self.tree / "gradle-arguments").read_text().splitlines()
        self.assertIn("-PtntmuxDistributionVersion=1001:0.2.0", arguments)
        self.assertIn("--configuration-cache", arguments)
        self.assertIn("--no-build-cache", arguments)
        self.assertNotIn("--no-configuration-cache", arguments)
        self.assertIn("0.2.0 (versionCode 1001)", result.stderr)

    def test_debug_apk_uses_configuration_cache_and_build_cache(self):
        build = "scripts/android/build-apk.py"
        (self.tree / build).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / build, self.tree / build)
        (self.tree / "scripts/ci").mkdir(parents=True, exist_ok=True)
        (self.tree / "scripts/ci/policy.py").touch()
        wrapper = self.tree / "android/gradlew"
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            'printf "%s\\n" "$@" > ../gradle-arguments\n'
            "mkdir -p app/build/outputs/apk/debug\n"
            "touch app/build/outputs/apk/debug/app-debug.apk\n"
        )
        wrapper.chmod(0o755)
        environment = dict(os.environ, TNTMUX_CI_RUN_DIR="")
        result = subprocess.run(
            [str(self.tree / build)],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        arguments = (self.tree / "gradle-arguments").read_text().splitlines()
        self.assertIn("--configuration-cache", arguments)
        self.assertNotIn("--no-configuration-cache", arguments)
        self.assertNotIn("--no-build-cache", arguments)

    def test_release_apk_uses_minified_variant_with_configuration_cache(self):
        build = "scripts/android/build-apk.py"
        (self.tree / build).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / build, self.tree / build)
        (self.tree / "scripts/ci").mkdir(parents=True, exist_ok=True)
        (self.tree / "scripts/ci/policy.py").touch()
        wrapper = self.tree / "android/gradlew"
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            'printf "%s\\n" "$@" > ../gradle-arguments\n'
            "mkdir -p app/build/outputs/apk/minified\n"
            "touch app/build/outputs/apk/minified/app-minified.apk\n"
        )
        wrapper.chmod(0o755)
        environment = dict(os.environ, TNTMUX_CI_RUN_DIR="")
        result = subprocess.run(
            [str(self.tree / build), "--release"],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        arguments = (self.tree / "gradle-arguments").read_text().splitlines()
        self.assertIn(":app:assembleMinified", arguments)
        self.assertIn("--configuration-cache", arguments)
        self.assertNotIn("--no-configuration-cache", arguments)
        self.assertNotIn("--no-build-cache", arguments)
        self.assertFalse(
            any(
                arg.startswith("-Pandroid.injected.signing.")
                for arg in arguments
            )
        )
        self.assertTrue(result.stdout.strip().endswith("app-minified.apk"))
        self.assertIn("com.tntmux.dev", result.stderr)

    def test_acceptance_build_omits_debug_lint_and_copies_all_apks(self):
        build = "scripts/android/build-apk.py"
        (self.tree / build).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / build, self.tree / build)
        (self.tree / "scripts/ci").mkdir(parents=True, exist_ok=True)
        (self.tree / "scripts/ci/policy.py").touch()
        (self.tree / "scripts/ci/gradle_run.py").write_text(
            "import subprocess, sys\n"
            "args = sys.argv[1:]\n"
            "if args[:1] == ['--']:\n"
            "    args = args[1:]\n"
            "raise SystemExit(subprocess.run(args).returncode)\n",
            encoding="utf-8",
        )
        outputs = (
            "app/build/outputs/apk/debug/app-debug.apk",
            "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
            "core/keyvault/build/outputs/apk/androidTest/debug/keyvault-debug-androidTest.apk",
            "core/secrets/build/outputs/apk/androidTest/debug/secrets-debug-androidTest.apk",
            "app/build/outputs/apk/minified/app-minified.apk",
            "app/smoke/build/outputs/apk/minified/smoke-minified.apk",
        )
        wrapper = self.tree / "android/gradlew"
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            'printf "%s\\n" "$@" > ../gradle-arguments\n'
            + "".join(
                f"mkdir -p $(dirname {path}) && printf 'apk' > {path}\n"
                for path in outputs
            ),
            encoding="utf-8",
        )
        wrapper.chmod(0o755)
        out_dir = self.dir / "acceptance-apks"
        environment = dict(os.environ, TNTMUX_CI_RUN_DIR="")
        result = subprocess.run(
            [str(self.tree / build), "--acceptance", str(out_dir)],
            capture_output=True,
            text=True,
            env=environment,
            timeout=30,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        arguments = (self.tree / "gradle-arguments").read_text().splitlines()
        self.assertNotIn(":app:lintDebug", arguments)
        for task in (
            ":app:checkCoverageIsolation",
            ":app:assembleDebug",
            ":app:assembleDebugAndroidTest",
            ":core:keyvault:assembleDebugAndroidTest",
            ":core:secrets:assembleDebugAndroidTest",
            ":app:assembleMinified",
            ":app:smoke:assembleMinified",
        ):
            self.assertIn(task, arguments)
        self.assertEqual(
            sorted(Path(path).name for path in outputs),
            sorted(p.name for p in out_dir.iterdir()),
        )

    def test_its_trailer_is_the_one_draft_release_writes(self):
        draft = (ROOT / "scripts/android/draft-release.py").read_text()
        self.assertIn(f'MARKER = "{MARKER}"', draft)
        for line in (
            "- Unsigned APK SHA-256: `{apk_sha256}`. Not yet signed:",
            "- Version code: {code}\\n",
            'unsigned = f"tntmux-{version}-unsigned.apk"',
            'native_symbols = f"tntmux-{version}-native-debug-symbols.zip"',
            "android/app/build/outputs/native-debug-symbols/release/native-debug-symbols.zip",
            "str(out / native_symbols)",
        ):
            self.assertIn(line, draft)

    def test_it_parses_for_macos_python_3_9(self):
        source = (ROOT / SCRIPT).read_text()
        ast.parse(source, filename=SCRIPT, feature_version=(3, 9))


if __name__ == "__main__":
    unittest.main()
