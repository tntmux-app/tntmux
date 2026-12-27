"""Unit tests for `scripts/android/upload-sentry-symbols.py` and `draft-release.py` Sentry hooks.

Uses stub `gh` and `sentry-cli` executables with no network calls or Gradle.
"""

import ast
import contextlib
import importlib.util
import io
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import tokenize
import unittest
from unittest import mock
import warnings
import zipfile

ROOT = Path(__file__).resolve().parents[2]
UPLOAD_SCRIPT = ROOT / "scripts/android/upload-sentry-symbols.py"
DRAFT_SCRIPT = ROOT / "scripts/android/draft-release.py"
TAG = "v0.2.0"
ASSET = "tntmux-0.2.0-native-debug-symbols.zip"
EXPECTED_ABIS = ("arm64-v8a", "x86_64")
EXPECTED_LIBS = (
    "libtntmux_ffi.so.dbg",
    "libjni_cb_term.so.dbg",
    "libtntmux_gl.so.dbg",
)

# Stub `gh` executable that logs invocations and copies the test archive.
STUB_GH = """#!/bin/sh
set -eu
PATH=/usr/bin:/bin
printf '%s\\t%s\\t%s\\n' "${STUB_GH_LABEL:-default}" "$PWD" "$*" >> "$STUB_STATE/gh_calls.log"
if [ -n "${STUB_GH_FAIL:-}" ]; then
  printf '%s\\n' "$STUB_GH_FAIL" >&2
  exit 1
fi
if [ "${1:-}" = "release" ] && [ "${2:-}" = "download" ]; then
  shift 3
  pattern=""
  dest_dir=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --pattern) pattern="$2"; shift 2 ;;
      --dir) dest_dir="$2"; shift 2 ;;
      --repo) shift 2 ;;
      *) shift ;;
    esac
  done
  cp "$STUB_GH_ASSET" "$dest_dir/$pattern"
  exit 0
fi
printf 'stub gh: unexpected args: %s\\n' "$*" >&2
exit 3
"""

# Stub `sentry-cli` executable that logs invocations and environment details.
STUB_SENTRY_CLI = """#!/bin/sh
set -eu
PATH=/usr/bin:/bin
printf '%s\\t%s\\t%s\\t%s\\n' \
  "${SENTRY_ORG:-}" "${SENTRY_PROJECT:-}" "${SENTRY_AUTH_TOKEN:-}" "$*" \
  >> "$STUB_STATE/sentry_calls.log"
if [ "$*" = "info" ]; then
  case "${STUB_SENTRY_INFO_MODE:-ok}" in
    fail)
      printf 'error: Auth token is required\\n' >&2
      exit 1
      ;;
    unauth)
      printf 'Sentry Server: https://sentry.io\\n'
      printf 'Default Organization: (none)\\n'
      printf 'Default Project: (none)\\n\\n'
      printf 'Authentication Info:\\n  Method: None\\n'
      exit 0
      ;;
    unauthorized)
      printf 'Sentry Server: https://sentry.io\\n'
      printf 'Default Organization: (none)\\n'
      printf 'Default Project: (none)\\n\\n'
      printf 'Authentication Info:\\n  Method: Unauthorized\\n'
      exit 0
      ;;
    empty)
      exit 0
      ;;
    *)
      printf 'Sentry Server: https://sentry.io\\n'
      printf 'Default Organization: %s\\n' "${SENTRY_ORG:-configured-org}"
      printf 'Default Project: %s\\n\\n' "${SENTRY_PROJECT:-configured-proj}"
      printf 'Authentication Info:\\n  Method: Auth Token\\n'
      exit 0
      ;;
  esac
fi
if [ "${1:-}" = "debug-files" ] && [ "${2:-}" = "upload" ]; then
  if [ -n "${STUB_SENTRY_UPLOAD_FAIL:-}" ]; then
    exit 1
  fi
  exit 0
fi
printf 'stub sentry-cli: unexpected args: %s\\n' "$*" >&2
exit 3
"""


def load_script_module(path, name):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


UPLOAD_MOD = load_script_module(UPLOAD_SCRIPT, "tntmux_upload_sentry_symbols")
DRAFT_MOD = load_script_module(DRAFT_SCRIPT, "tntmux_draft_release")


def write_executable(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    path.chmod(0o755)
    return path


def make_symbols_zip(
    path,
    abis=EXPECTED_ABIS,
    libs=EXPECTED_LIBS,
    extra_entries=(),
    empty_paths=(),
    payload_overrides=None,
):
    empty_set = set(empty_paths)
    overrides = {} if payload_overrides is None else payload_overrides
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for abi in abis:
            zf.writestr(f"{abi}/", b"")
            for lib in libs:
                rel = f"{abi}/{lib}"
                if rel in empty_set:
                    payload = b""
                elif rel in overrides:
                    payload = overrides[rel]
                else:
                    payload = b"\x7fELF-test-symbols"
                zf.writestr(rel, payload)
        for entry, payload, external_attr in extra_entries:
            info = zipfile.ZipInfo(entry)
            if external_attr is not None:
                info.external_attr = external_attr
            zf.writestr(info, payload)
    return path


def has_parenthesized_with(source):
    """Returns True if Python source contains a Python 3.10+ parenthesized `with (`."""
    tokens = list(tokenize.generate_tokens(io.StringIO(source).readline))
    ignored = {
        tokenize.NL,
        tokenize.NEWLINE,
        tokenize.COMMENT,
        tokenize.INDENT,
        tokenize.DEDENT,
    }
    for idx, tok in enumerate(tokens):
        if tok.type == tokenize.NAME and tok.string == "with":
            next_idx = idx + 1
            while next_idx < len(tokens) and tokens[next_idx].type in ignored:
                next_idx += 1
            if (
                next_idx < len(tokens)
                and tokens[next_idx].type == tokenize.OP
                and tokens[next_idx].string == "("
            ):
                return True
    return False


class UploadSentrySymbolsTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.state = self.root / "state"
        self.state.mkdir()
        self.bin_dir = self.root / "bin"
        self.bin_dir.mkdir()
        self.home_dir = self.root / "home"
        self.home_dir.mkdir()
        self.gh = write_executable(self.bin_dir / "gh", STUB_GH)
        self.sentry_cli = write_executable(
            self.bin_dir / "sentry-cli", STUB_SENTRY_CLI
        )
        self.valid_zip = make_symbols_zip(self.root / ASSET)

    def make_env(self, include_bin=True, extra=None):
        env = {
            "PATH": str(self.bin_dir) if include_bin else "",
            "HOME": str(self.home_dir),
            "STUB_STATE": str(self.state),
            "STUB_GH_ASSET": str(self.valid_zip),
        }
        if extra:
            env.update(extra)
        return env

    def run_upload(self, *args, env=None):
        target_env = self.make_env() if env is None else env
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        returncode = 0
        with mock.patch.dict(os.environ, target_env, clear=True):
            with contextlib.redirect_stdout(stdout_buf):
                with contextlib.redirect_stderr(stderr_buf):
                    try:
                        returncode = UPLOAD_MOD.main(list(args))
                    except SystemExit as exc:
                        returncode = (
                            exc.code if isinstance(exc.code, int) else 1
                        )
        return subprocess.CompletedProcess(
            args=[str(UPLOAD_SCRIPT), *args],
            returncode=returncode,
            stdout=stdout_buf.getvalue(),
            stderr=stderr_buf.getvalue(),
        )

    def read_gh_calls(self):
        path = self.state / "gh_calls.log"
        if not path.is_file():
            return []
        rows = []
        for line in path.read_text(encoding="utf-8").splitlines():
            label, cwd, argv = line.split("\t", 2)
            rows.append({"label": label, "cwd": cwd, "argv": argv.split()})
        return rows

    def read_sentry_calls(self):
        path = self.state / "sentry_calls.log"
        if not path.is_file():
            return []
        rows = []
        for line in path.read_text(encoding="utf-8").splitlines():
            org, project, token, argv = line.split("\t", 3)
            rows.append(
                {
                    "org": org,
                    "project": project,
                    "token": token,
                    "argv": argv.split(),
                }
            )
        return rows

    def test_script_is_executable_and_prints_help(self):
        self.assertTrue(os.access(UPLOAD_SCRIPT, os.X_OK))
        for flag in ("-h", "--help"):
            with self.subTest(flag=flag):
                res = subprocess.run(
                    [str(UPLOAD_SCRIPT), flag],
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(0, res.returncode, res.stderr)
                self.assertIn("--dry-run", res.stdout)
                self.assertIn("--file", res.stdout)

    def test_tag_mode_downloads_validates_checks_auth_and_uploads_with_wait(
        self,
    ):
        res = self.run_upload(TAG)
        self.assertEqual(0, res.returncode, res.stderr)
        gh_calls = self.read_gh_calls()
        self.assertEqual(1, len(gh_calls))
        gh_argv = gh_calls[0]["argv"]
        self.assertEqual(
            ["release", "download", TAG, "--pattern", ASSET], gh_argv[:5]
        )
        self.assertEqual("--dir", gh_argv[5])
        self.assertEqual(str(ROOT), gh_calls[0]["cwd"])

        sentry_calls = self.read_sentry_calls()
        self.assertEqual(2, len(sentry_calls))
        self.assertEqual(["info"], sentry_calls[0]["argv"])
        self.assertEqual("tntmux", sentry_calls[0]["org"])
        self.assertEqual("tntmux", sentry_calls[0]["project"])
        upload_argv = sentry_calls[1]["argv"]
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "tntmux",
                "--project",
                "tntmux",
                "--wait",
                "--",
            ],
            upload_argv[:8],
        )
        self.assertTrue(upload_argv[8].endswith(ASSET))
        self.assertNotIn("--no-upload", upload_argv)
        self.assertIn("validated 6 native debug symbol files", res.stderr)
        self.assertIn("uploaded and verified native debug symbols", res.stderr)

    def test_tag_mode_falls_back_to_mac_signing_tools_gh(self):
        mac_gh = write_executable(
            self.home_dir / ".cache/tntmux/signing-tools/gh-mac/bin/gh",
            STUB_GH,
        )
        env = self.make_env(
            include_bin=False,
            extra={
                "TNTMUX_SENTRY_CLI": str(self.sentry_cli),
                "STUB_GH_LABEL": "mac-signing-tools",
            },
        )
        res = self.run_upload(TAG, env=env)
        self.assertEqual(0, res.returncode, res.stderr)
        gh_calls = self.read_gh_calls()
        self.assertEqual(1, len(gh_calls))
        self.assertEqual("mac-signing-tools", gh_calls[0]["label"])
        self.assertTrue(mac_gh.is_file())

    def test_file_mode_uploads_local_zip_without_gh(self):
        env = self.make_env(
            include_bin=False,
            extra={"TNTMUX_SENTRY_CLI": str(self.sentry_cli)},
        )
        res = self.run_upload("--file", str(self.valid_zip), env=env)
        self.assertEqual(0, res.returncode, res.stderr)
        self.assertEqual([], self.read_gh_calls())
        sentry_calls = self.read_sentry_calls()
        self.assertEqual(2, len(sentry_calls))
        self.assertEqual(["info"], sentry_calls[0]["argv"])
        self.assertEqual("tntmux", sentry_calls[0]["org"])
        self.assertEqual("tntmux", sentry_calls[0]["project"])
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "tntmux",
                "--project",
                "tntmux",
                "--wait",
                "--",
                os.path.abspath(str(self.valid_zip)),
            ],
            sentry_calls[1]["argv"],
        )

    def test_file_mode_preserves_symlink_zip_suffix(self):
        blob = self.root / "symbols_blob"
        shutil.copy2(self.valid_zip, blob)
        link = self.root / "linked-symbols.zip"
        link.symlink_to(blob)
        res = self.run_upload("--file", str(link))
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_calls = self.read_sentry_calls()
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "tntmux",
                "--project",
                "tntmux",
                "--wait",
                "--",
                os.path.abspath(str(link)),
            ],
            sentry_calls[1]["argv"],
        )

    def test_dry_run_passes_no_upload_and_omits_wait(self):
        res = self.run_upload("--dry-run", "--file", str(self.valid_zip))
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_calls = self.read_sentry_calls()
        self.assertEqual(2, len(sentry_calls))
        upload_argv = sentry_calls[1]["argv"]
        self.assertIn("--no-upload", upload_argv)
        self.assertNotIn("--wait", upload_argv)
        self.assertIn("dry run", res.stderr)
        self.assertIn("nothing uploaded", res.stderr)

    def test_forwards_org_project_and_repo(self):
        res = self.run_upload(
            "--org",
            "example-org",
            "--project",
            "example-project",
            "--repo",
            "example-owner/example-repo",
            TAG,
        )
        self.assertEqual(0, res.returncode, res.stderr)
        gh_argv = self.read_gh_calls()[0]["argv"]
        self.assertIn("--repo", gh_argv)
        repo_idx = gh_argv.index("--repo")
        self.assertEqual("example-owner/example-repo", gh_argv[repo_idx + 1])

        sentry_calls = self.read_sentry_calls()
        self.assertEqual(["info"], sentry_calls[0]["argv"])
        self.assertEqual("example-org", sentry_calls[0]["org"])
        self.assertEqual("example-project", sentry_calls[0]["project"])
        upload_argv = sentry_calls[1]["argv"]
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "example-org",
                "--project",
                "example-project",
                "--wait",
                "--",
            ],
            upload_argv[:-1],
        )

    def test_org_and_project_env_override_and_cli_precedence(self):
        # Environment variables override the default `tntmux` slugs.
        env = self.make_env(
            extra={"SENTRY_ORG": "env-org", "SENTRY_PROJECT": "env-proj"}
        )
        res = self.run_upload("--file", str(self.valid_zip), env=env)
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_calls = self.read_sentry_calls()
        self.assertEqual("env-org", sentry_calls[0]["org"])
        self.assertEqual("env-proj", sentry_calls[0]["project"])
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "env-org",
                "--project",
                "env-proj",
                "--wait",
                "--",
                os.path.abspath(str(self.valid_zip)),
            ],
            sentry_calls[1]["argv"],
        )

        # Explicit flags override environment variables.
        (self.state / "sentry_calls.log").unlink()
        res = self.run_upload(
            "--org",
            "cli-org",
            "--project",
            "cli-proj",
            "--file",
            str(self.valid_zip),
            env=env,
        )
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_calls = self.read_sentry_calls()
        self.assertEqual("cli-org", sentry_calls[0]["org"])
        self.assertEqual("cli-proj", sentry_calls[0]["project"])
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "cli-org",
                "--project",
                "cli-proj",
                "--wait",
                "--",
                os.path.abspath(str(self.valid_zip)),
            ],
            sentry_calls[1]["argv"],
        )

        # Blank environment values fall back to the `tntmux` defaults.
        (self.state / "sentry_calls.log").unlink()
        blank_env = self.make_env(
            extra={"SENTRY_ORG": "   ", "SENTRY_PROJECT": ""}
        )
        res = self.run_upload("--file", str(self.valid_zip), env=blank_env)
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_calls = self.read_sentry_calls()
        self.assertEqual("tntmux", sentry_calls[0]["org"])
        self.assertEqual("tntmux", sentry_calls[0]["project"])
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "tntmux",
                "--project",
                "tntmux",
                "--wait",
                "--",
                os.path.abspath(str(self.valid_zip)),
            ],
            sentry_calls[1]["argv"],
        )

        # Flag-shaped environment values are rejected with exit code 2 before calling sentry-cli.
        (self.state / "sentry_calls.log").unlink()
        bad_env = self.make_env(extra={"SENTRY_ORG": "--bad"})
        res = self.run_upload("--file", str(self.valid_zip), env=bad_env)
        self.assertEqual(2, res.returncode)
        self.assertIn("invalid SENTRY_ORG value", res.stderr)
        self.assertEqual([], self.read_sentry_calls())

    def test_rejects_bad_tag_format_and_invalid_cli_combinations(self):
        for bad_args in (
            ("",),
            ("0.2.0",),
            ("v0.2",),
            ("v0.2.0-rc1",),
            ("v0.2.0.1",),
            (),
            (TAG, "--file", str(self.valid_zip)),
            ("--file", "", TAG),
            ("--file", ""),
            ("--file", str(self.valid_zip), "--repo", "owner/repo"),
            ("--file", str(self.valid_zip), "--repo", ""),
            ("--org", "", "--file", str(self.valid_zip)),
            ("--project", "--bad", "--file", str(self.valid_zip)),
            ("--repo", "not-a-repo", TAG),
            ("--repo=-bad/repo", TAG),
            ("--repo=../..", TAG),
            ("--repo=owner/-bad", TAG),
            ("--repo=owner/.", TAG),
            ("--repo=owner/..", TAG),
        ):
            with self.subTest(args=bad_args):
                res = self.run_upload(*bad_args)
                self.assertEqual(2, res.returncode, res.stderr)
                self.assertEqual([], self.read_sentry_calls())

    def test_rejects_non_lowercase_zip_suffix(self):
        for filename in ("symbols.ZIP", "symbols"):
            with self.subTest(filename=filename):
                path = self.root / filename
                shutil.copy2(self.valid_zip, path)
                res = self.run_upload("--file", str(path))
                self.assertEqual(2, res.returncode, res.stderr)
                self.assertIn(".zip", res.stderr)
                self.assertEqual([], self.read_sentry_calls())

    def test_rejects_missing_or_directory_file(self):
        dir_zip = self.root / "not-a-file.zip"
        dir_zip.mkdir()
        for bad_path in (self.root / "does-not-exist.zip", dir_zip):
            with self.subTest(path=bad_path):
                res = self.run_upload("--file", str(bad_path))
                self.assertNotEqual(0, res.returncode)
                self.assertIn("regular file", res.stderr)
                self.assertEqual([], self.read_sentry_calls())

    def test_rejects_corrupt_empty_and_bad_deflate_zip(self):
        corrupt = self.root / "corrupt.zip"
        corrupt.write_bytes(b"not a zip archive")
        res = self.run_upload("--file", str(corrupt))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("invalid zip archive", res.stderr)

        empty = self.root / "empty.zip"
        with zipfile.ZipFile(empty, "w"):
            pass
        res = self.run_upload("--file", str(empty))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("empty", res.stderr)

        bad_deflate = self.root / "bad-deflate.zip"
        make_symbols_zip(
            bad_deflate,
            payload_overrides={
                "arm64-v8a/libtntmux_ffi.so.dbg": b"\x7fELF" + b"A" * 512
            },
        )
        raw = bytearray(bad_deflate.read_bytes())
        with zipfile.ZipFile(bad_deflate, "r") as zf:
            info = zf.getinfo("arm64-v8a/libtntmux_ffi.so.dbg")
            local_off = info.header_offset
            name_len = int.from_bytes(
                raw[local_off + 26 : local_off + 28], "little"
            )
            extra_len = int.from_bytes(
                raw[local_off + 28 : local_off + 30], "little"
            )
            data_start = local_off + 30 + name_len + extra_len
            data_end = data_start + info.compress_size
        # Reserve-bit deflate block (0x06) triggers zlib.error during testzip().
        raw[data_start:data_end] = b"\x06" * (data_end - data_start)
        bad_deflate.write_bytes(bytes(raw))
        res = self.run_upload("--file", str(bad_deflate))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("corrupt", res.stderr)
        self.assertNotIn("Traceback", res.stderr)
        self.assertEqual([], self.read_sentry_calls())

    def test_rejects_zip_slip_symlink_duplicate_and_unsafe_entries(self):
        cases = (
            ("../evil.so.dbg", b"x", None, "unsafe path"),
            ("arm64-v8a/../../evil.so.dbg", b"x", None, "unsafe path"),
            ("/etc/passwd", b"x", None, "unsafe path"),
            ("arm64-v8a\\evil.so.dbg", b"x", None, "unsafe path"),
            ("./arm64-v8a/extra.so.dbg", b"x", None, "unsafe path"),
            ("C:foo.so.dbg", b"x", None, "unsafe path"),
            (
                "arm64-v8a/link.so.dbg",
                b"target",
                (stat.S_IFLNK | 0o777) << 16,
                "symlink",
            ),
            (
                "arm64-v8a/libtntmux_ffi.so.dbg",
                b"\x7fELF-dup",
                None,
                "duplicate entry",
            ),
        )
        for idx, (entry, payload, attr, expected_err) in enumerate(cases):
            with self.subTest(entry=entry):
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore", UserWarning)
                    bad_zip = make_symbols_zip(
                        self.root / f"bad-{idx}.zip",
                        extra_entries=[(entry, payload, attr)],
                    )
                res = self.run_upload("--file", str(bad_zip))
                self.assertNotEqual(0, res.returncode)
                self.assertIn(expected_err, res.stderr)
                self.assertEqual([], self.read_sentry_calls())

        # Patch a zip entry filename to contain a raw NUL byte.
        nul_zip = make_symbols_zip(
            self.root / "bad-nul.zip",
            extra_entries=[("arm64-v8a/evilX.so.dbg", b"x", None)],
        )
        patched = nul_zip.read_bytes().replace(
            b"arm64-v8a/evilX.so.dbg", b"arm64-v8a/evil\x00.so.dbg"
        )
        nul_zip.write_bytes(patched)
        res = self.run_upload("--file", str(nul_zip))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("unsafe path", res.stderr)
        self.assertEqual([], self.read_sentry_calls())

    def test_rejects_missing_abi_missing_library_empty_or_non_elf_symbol_file(
        self,
    ):
        one_abi = make_symbols_zip(
            self.root / "one-abi.zip", abis=("arm64-v8a",)
        )
        res = self.run_upload("--file", str(one_abi))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("x86_64/libtntmux_ffi.so.dbg", res.stderr)

        missing_lib = make_symbols_zip(
            self.root / "missing-lib.zip",
            libs=("libtntmux_ffi.so.dbg", "libjni_cb_term.so.dbg"),
        )
        res = self.run_upload("--file", str(missing_lib))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("libtntmux_gl.so.dbg", res.stderr)

        empty_lib = make_symbols_zip(
            self.root / "empty-lib.zip",
            empty_paths=("arm64-v8a/libtntmux_ffi.so.dbg",),
        )
        res = self.run_upload("--file", str(empty_lib))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("empty symbol files", res.stderr)

        non_elf = make_symbols_zip(
            self.root / "non-elf.zip",
            payload_overrides={
                "x86_64/libtntmux_gl.so.dbg": b"not-an-elf-binary"
            },
        )
        res = self.run_upload("--file", str(non_elf))
        self.assertNotEqual(0, res.returncode)
        self.assertIn("non-ELF symbol files", res.stderr)
        self.assertIn("x86_64/libtntmux_gl.so.dbg", res.stderr)
        self.assertEqual([], self.read_sentry_calls())

    def test_fails_when_sentry_cli_or_gh_is_missing(self):
        env_no_tools = self.make_env(include_bin=False)
        res = self.run_upload("--file", str(self.valid_zip), env=env_no_tools)
        self.assertNotEqual(0, res.returncode)
        self.assertIn("sentry-cli not found", res.stderr)

        env_no_gh = self.make_env(
            include_bin=False,
            extra={"TNTMUX_SENTRY_CLI": str(self.sentry_cli)},
        )
        res = self.run_upload(TAG, env=env_no_gh)
        self.assertNotEqual(0, res.returncode)
        self.assertIn("gh not found", res.stderr)

    def test_fails_closed_when_sentry_info_unauthenticated_or_fails(self):
        for mode, expected_msg in (
            ("fail", "sentry-cli info failed"),
            ("unauth", "sentry-cli is not authenticated"),
            ("unauthorized", "sentry-cli is not authenticated"),
            ("empty", "sentry-cli is not authenticated"),
        ):
            with self.subTest(mode=mode):
                log = self.state / "sentry_calls.log"
                if log.exists():
                    log.unlink()
                env = self.make_env(extra={"STUB_SENTRY_INFO_MODE": mode})
                res = self.run_upload("--file", str(self.valid_zip), env=env)
                self.assertNotEqual(0, res.returncode)
                self.assertIn(expected_msg, res.stderr)
                calls = self.read_sentry_calls()
                self.assertEqual([["info"]], [c["argv"] for c in calls])

    def test_fails_when_gh_download_or_sentry_upload_fails(self):
        gh_fail_env = self.make_env(extra={"STUB_GH_FAIL": "release not found"})
        res = self.run_upload(TAG, env=gh_fail_env)
        self.assertNotEqual(0, res.returncode)
        self.assertIn("could not download", res.stderr)
        self.assertEqual([], self.read_sentry_calls())

        upload_fail_env = self.make_env(extra={"STUB_SENTRY_UPLOAD_FAIL": "1"})
        res = self.run_upload(
            "--file", str(self.valid_zip), env=upload_fail_env
        )
        self.assertNotEqual(0, res.returncode)
        self.assertIn("sentry-cli debug-files upload failed", res.stderr)


class DraftReleaseSentryHookTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.notes = self.root / "NOTES.md"
        self.notes.write_text("Release highlights.\n", encoding="utf-8")

    def _run_draft_in_process(self, *args, env=None):
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        returncode = 0
        target_env = dict(os.environ) if env is None else env
        with mock.patch.dict(os.environ, target_env, clear=True):
            with contextlib.redirect_stdout(stdout_buf):
                with contextlib.redirect_stderr(stderr_buf):
                    try:
                        returncode = DRAFT_MOD.main(list(args))
                    except SystemExit as exc:
                        returncode = (
                            exc.code if isinstance(exc.code, int) else 1
                        )
        return subprocess.CompletedProcess(
            args=[str(DRAFT_SCRIPT), *args],
            returncode=returncode,
            stdout=stdout_buf.getvalue(),
            stderr=stderr_buf.getvalue(),
        )

    def test_help_documents_upload_sentry_and_bad_args_exit_2(self):
        help_res = self._run_draft_in_process("--help")
        self.assertEqual(0, help_res.returncode, help_res.stderr)
        self.assertIn("--upload-sentry", help_res.stdout)

        missing_res = self._run_draft_in_process(str(self.root / "missing.md"))
        self.assertEqual(2, missing_res.returncode)

        bad_flag_res = self._run_draft_in_process(
            "--unknown-flag", str(self.notes)
        )
        self.assertEqual(2, bad_flag_res.returncode)

    def test_refuses_upload_sentry_when_dsn_is_unset_or_blank(self):
        for dsn_value in (None, "", "   "):
            with self.subTest(dsn=dsn_value):
                env = dict(os.environ)
                env.pop("TNTMUX_SENTRY_DSN", None)
                if dsn_value is not None:
                    env["TNTMUX_SENTRY_DSN"] = dsn_value
                res = self._run_draft_in_process(
                    "--upload-sentry", str(self.notes), env=env
                )
                self.assertNotEqual(0, res.returncode)
                self.assertIn("TNTMUX_SENTRY_DSN", res.stderr)

    def _make_stub_tree(self):
        tree = self.root / "tree"
        (tree / "scripts/android").mkdir(parents=True)
        (tree / "scripts/ci").mkdir(parents=True)
        (tree / "android/ffi").mkdir(parents=True)
        shutil.copy2(DRAFT_SCRIPT, tree / "scripts/android/draft-release.py")
        shutil.copy2(
            UPLOAD_SCRIPT, tree / "scripts/android/upload-sentry-symbols.py"
        )
        shutil.copy2(
            ROOT / "android/ffi/rust-library.properties",
            tree / "android/ffi/rust-library.properties",
        )
        (tree / "THIRD_PARTY_NOTICES").write_text("notices\n", encoding="utf-8")
        (tree / "scripts/android/version.sh").write_text(
            'tntmux_version_name() { echo "0.2.0"; }\n'
            'tntmux_version_code() { echo "1001"; }\n',
            encoding="utf-8",
        )
        (tree / "scripts/ci/third_party_notices.py").write_text(
            "raise SystemExit(0)\n", encoding="utf-8"
        )

        # Build stub produces APK, mapping, and native debug symbols zip.
        apk_out = (
            tree
            / "android/app/build/outputs/apk/release/app-release-unsigned.apk"
        )
        mapping_out = (
            tree / "android/app/build/outputs/mapping/release/mapping.txt"
        )
        symbols_out = (
            tree / "android/app/build/outputs/native-debug-symbols/release/"
            "native-debug-symbols.zip"
        )
        apk_out.parent.mkdir(parents=True)
        mapping_out.parent.mkdir(parents=True)
        symbols_out.parent.mkdir(parents=True)
        apk_out.write_bytes(b"fake-apk")
        mapping_out.write_text("# compiler: R8\n", encoding="utf-8")
        make_symbols_zip(symbols_out)

        (tree / "scripts/android/build-apk.py").write_text(
            f"print({str(apk_out)!r})\n", encoding="utf-8"
        )

        bin_dir = self.root / "draft-bin"
        state_dir = self.root / "draft-state"
        state_dir.mkdir(exist_ok=True)
        write_executable(
            bin_dir / "git",
            """#!/bin/sh
case "${1:-}" in
  fetch) exit 0 ;;
  rev-parse) echo "0123456789abcdef0123456789abcdef01234567"; exit 0 ;;
  rev-list) echo "0123456789abcdef0123456789abcdef01234567"; exit 0 ;;
  ls-remote) exit 2 ;;
  *) exit 1 ;;
esac
""",
        )
        write_executable(
            bin_dir / "gh",
            """#!/bin/sh
set -eu
printf '%s\\n' "$*" >> "$STUB_STATE/draft_gh_calls.log"
case "${1:-} ${2:-}" in
  "auth status") exit 0 ;;
  "release view") exit 1 ;;
  "release create") exit 0 ;;
  *) exit 3 ;;
esac
""",
        )
        write_executable(bin_dir / "sentry-cli", STUB_SENTRY_CLI)
        return tree, bin_dir, state_dir

    def test_draft_release_upload_sentry_flag_and_reminder(self):
        tree, bin_dir, state_dir = self._make_stub_tree()
        base_env = dict(
            os.environ,
            PATH=f"{bin_dir}{os.pathsep}{os.environ.get('PATH', '')}",
            STUB_STATE=str(state_dir),
            SENTRY_ORG="env-org",
            SENTRY_PROJECT="env-project",
            SENTRY_AUTH_TOKEN="test-token",
        )
        dsn = "https://abc123@example.ingest.sentry.io/42"

        # 1. DSN set, --upload-sentry passed: uploads automatically.
        env_upload = dict(base_env, TNTMUX_SENTRY_DSN=dsn)
        res = subprocess.run(
            [
                sys.executable,
                str(tree / "scripts/android/draft-release.py"),
                "--upload-sentry",
                str(self.notes),
            ],
            capture_output=True,
            text=True,
            env=env_upload,
            timeout=30,
        )
        self.assertEqual(0, res.returncode, res.stderr)
        sentry_lines = (
            (state_dir / "sentry_calls.log")
            .read_text(encoding="utf-8")
            .splitlines()
        )
        self.assertEqual(2, len(sentry_lines))
        org, proj, token, info_argv = sentry_lines[0].split("\t", 3)
        self.assertEqual("info", info_argv)
        self.assertEqual("env-org", org)
        self.assertEqual("env-project", proj)
        self.assertEqual("test-token", token)
        _, _, _, upload_argv = sentry_lines[1].split("\t", 3)
        upload_parts = upload_argv.split()
        self.assertEqual(
            [
                "debug-files",
                "upload",
                "--org",
                "env-org",
                "--project",
                "env-project",
                "--wait",
                "--",
            ],
            upload_parts[:8],
        )
        self.assertTrue(upload_parts[8].endswith(ASSET))
        self.assertNotIn("upload native debug symbols to Sentry:", res.stderr)

        # 2. DSN set, --upload-sentry omitted: prints copy-paste reminder.
        (state_dir / "sentry_calls.log").unlink()
        res_remind = subprocess.run(
            [
                sys.executable,
                str(tree / "scripts/android/draft-release.py"),
                str(self.notes),
            ],
            capture_output=True,
            text=True,
            env=env_upload,
            timeout=30,
        )
        self.assertEqual(0, res_remind.returncode, res_remind.stderr)
        self.assertFalse((state_dir / "sentry_calls.log").exists())
        self.assertIn(
            f"scripts/android/upload-sentry-symbols.py {TAG}",
            res_remind.stderr,
        )

        # 3. DSN unset, --upload-sentry omitted: default behavior unchanged.
        env_no_dsn = dict(base_env)
        env_no_dsn.pop("TNTMUX_SENTRY_DSN", None)
        res_off = subprocess.run(
            [
                sys.executable,
                str(tree / "scripts/android/draft-release.py"),
                str(self.notes),
            ],
            capture_output=True,
            text=True,
            env=env_no_dsn,
            timeout=30,
        )
        self.assertEqual(0, res_off.returncode, res_off.stderr)
        self.assertNotIn("upload-sentry-symbols.py", res_off.stderr)

        # 4. DSN set, --upload-sentry fails: reports retry command.
        env_fail = dict(env_upload, STUB_SENTRY_UPLOAD_FAIL="1")
        res_fail = subprocess.run(
            [
                sys.executable,
                str(tree / "scripts/android/draft-release.py"),
                "--upload-sentry",
                str(self.notes),
            ],
            capture_output=True,
            text=True,
            env=env_fail,
            timeout=30,
        )
        self.assertNotEqual(0, res_fail.returncode)
        self.assertIn(
            f"scripts/android/upload-sentry-symbols.py {TAG}",
            res_fail.stderr,
        )


class Python39CompatibilityTests(unittest.TestCase):
    def test_release_scripts_parse_under_python_3_9_without_parenthesized_with(
        self,
    ):
        for path in (
            UPLOAD_SCRIPT,
            DRAFT_SCRIPT,
            Path(__file__).resolve(),
        ):
            with self.subTest(path=path.name):
                source = path.read_text(encoding="utf-8")
                ast.parse(source, filename=str(path), feature_version=(3, 9))
                self.assertFalse(
                    has_parenthesized_with(source),
                    f"{path} contains a Python 3.10+ parenthesized with statement",
                )


if __name__ == "__main__":
    unittest.main()
