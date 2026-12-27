#!/usr/bin/env python3
"""Upload release native debug symbols to Sentry (docs/releasing.md).

Downloads `tntmux-X.Y.Z-native-debug-symbols.zip` from a GitHub release (draft
or published) via `gh`, or reads a local archive via `--file`, validates its
contents against `android/ffi/rust-library.properties`, verifies `sentry-cli`
authentication via `sentry-cli info`, and runs `sentry-cli debug-files upload`.

With `--dry-run`, passes `--no-upload` so `sentry-cli` inspects every `.so.dbg`
file and verifies valid ELF Debug IDs without uploading. For live uploads,
passes `--wait` so `sentry-cli` waits for server-side processing to finish and
exits non-zero on processing failures.

Compatible with macOS's system Python 3.9 and the Python standard library only.

Usage:
  scripts/android/upload-sentry-symbols.py [--dry-run] [--org ORG] [--project PROJECT] [--repo OWNER/REPO] vX.Y.Z
  scripts/android/upload-sentry-symbols.py [--dry-run] [--org ORG] [--project PROJECT] --file PATH
"""

import argparse
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile
import zlib

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]
FFI_INPUTS = "android/ffi/rust-library.properties"
TAG_RE = re.compile(r"\Av[0-9]+\.[0-9]+\.[0-9]+\Z")
REPO_RE = re.compile(
    r"\A(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?"
    r"(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+/)?"
    r"[A-Za-z0-9][A-Za-z0-9._-]*/"
    r"(?!\.{1,2}\Z)[A-Za-z0-9._][A-Za-z0-9._-]*\Z"
)
ELF_MAGIC = b"\x7fELF"
DEFAULT_SENTRY_ORG = "tntmux"
DEFAULT_SENTRY_PROJECT = "tntmux"


def die(message, code=1):
    """Prints an error message to `stderr` and exits."""
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(code)


def _resolve_explicit_tool(raw, label, env):
    value = raw.strip()
    if not value:
        die(f"{label} path cannot be empty", code=2)
    if os.sep in value or (os.altsep and os.altsep in value):
        candidate = Path(value).expanduser()
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate.resolve())
        die(f"{label} is not an executable file: {value}")
    found = shutil.which(value, path=env.get("PATH"))
    if not found:
        die(f"{label} not found on PATH: {value}")
    return found


def resolve_gh(explicit=None, env=None):
    """Finds the `gh` executable from arguments, environment, `PATH`, or signing tools."""
    env = os.environ if env is None else env
    if explicit is not None:
        return _resolve_explicit_tool(explicit, "--gh", env)
    env_gh = env.get("TNTMUX_GH", "").strip()
    if env_gh:
        return _resolve_explicit_tool(env_gh, "TNTMUX_GH", env)
    found = shutil.which("gh", path=env.get("PATH"))
    if found:
        return found

    candidates = []
    signing_tools = env.get("TNTMUX_SIGNING_TOOLS", "").strip()
    if signing_tools:
        candidates.append(Path(signing_tools) / "gh-mac/bin/gh")
    xdg_cache = env.get("XDG_CACHE_HOME", "").strip()
    if xdg_cache:
        candidates.append(
            Path(xdg_cache) / "tntmux/signing-tools/gh-mac/bin/gh"
        )
    home_dir = env.get("HOME", "").strip()
    home = Path(home_dir) if home_dir else Path.home()
    candidates.append(home / ".cache/tntmux/signing-tools/gh-mac/bin/gh")

    for candidate in candidates:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate.resolve())

    die(
        "gh not found; install GitHub CLI, set TNTMUX_GH or --gh, run "
        "`scripts/android/sign-release.py --tools` on the signing Mac, or pass "
        "--file with a local archive"
    )


def resolve_sentry_cli(explicit=None, env=None):
    """Finds the `sentry-cli` executable from arguments, environment, or `PATH`."""
    env = os.environ if env is None else env
    if explicit is not None:
        return _resolve_explicit_tool(explicit, "--sentry-cli", env)
    env_cli = env.get("TNTMUX_SENTRY_CLI", "").strip()
    if env_cli:
        return _resolve_explicit_tool(env_cli, "TNTMUX_SENTRY_CLI", env)
    found = shutil.which("sentry-cli", path=env.get("PATH"))
    if found:
        return found
    die(
        "sentry-cli not found; install sentry-cli (or set TNTMUX_SENTRY_CLI or "
        "--sentry-cli) and authenticate with SENTRY_AUTH_TOKEN, "
        "`sentry-cli login`, or ~/.sentryclirc"
    )


def read_native_symbol_spec(root=SRC_ROOT):
    """Reads expected `ABIs` and native debug-symbol filenames from repo config."""
    props = Path(root) / FFI_INPUTS
    if not props.is_file():
        die(f"missing {FFI_INPUTS} at {props}")
    settings = dict(
        re.findall(
            r"(?m)^[ \t]*(library|abis)[ \t]*=(.*)$",
            props.read_text(encoding="utf-8"),
        )
    )
    library = settings.get("library", "").strip()
    abis = tuple(sorted(set(settings.get("abis", "").split())))
    if not library or not abis:
        die(f"{FFI_INPUTS} must name the FFI library and its supported ABIs")
    libraries = (
        f"lib{library}.so.dbg",
        "libjni_cb_term.so.dbg",
        "libtntmux_gl.so.dbg",
    )
    return abis, libraries


def _check_raw_zip_names(zip_path, infos, start_dir):
    """Rejects NUL bytes in raw zip filenames that `ZipInfo` truncates."""
    try:
        with open(zip_path, "rb") as handle:
            for info in infos:
                handle.seek(info.header_offset)
                header = handle.read(30)
                if len(header) != 30 or header[:4] != b"PK\x03\x04":
                    die(f"corrupt zip header in {zip_path}: {info.filename!r}")
                name_len = int.from_bytes(header[26:28], "little")
                raw_name = handle.read(name_len)
                if len(raw_name) != name_len:
                    die(
                        f"truncated zip header in {zip_path}: {info.filename!r}"
                    )
                if b"\x00" in raw_name:
                    decoded = raw_name.decode("utf-8", errors="replace")
                    die(f"unsafe path in archive {zip_path}: {decoded!r}")
            if isinstance(start_dir, int) and start_dir >= 0:
                handle.seek(start_dir)
                for _ in range(len(infos)):
                    cd_header = handle.read(46)
                    if len(cd_header) != 46 or cd_header[:4] != b"PK\x01\x02":
                        break
                    name_len = int.from_bytes(cd_header[28:30], "little")
                    extra_len = int.from_bytes(cd_header[30:32], "little")
                    comment_len = int.from_bytes(cd_header[32:34], "little")
                    raw_name = handle.read(name_len)
                    if len(raw_name) != name_len:
                        die(f"truncated central directory in {zip_path}")
                    if b"\x00" in raw_name:
                        decoded = raw_name.decode("utf-8", errors="replace")
                        die(f"unsafe path in archive {zip_path}: {decoded!r}")
                    handle.seek(extra_len + comment_len, os.SEEK_CUR)
    except OSError as exc:
        die(f"invalid zip archive {zip_path}: {exc}")


def validate_symbols_zip(zip_path, root=SRC_ROOT):
    """Validates archive integrity, path safety, and expected symbol entries."""
    abis, libraries = read_native_symbol_spec(root)
    try:
        archive = zipfile.ZipFile(zip_path)
    except (zipfile.BadZipFile, OSError, EOFError) as exc:
        die(f"invalid zip archive {zip_path}: {exc}")

    with archive:
        infos = archive.infolist()
        if not infos:
            die(f"native debug symbols archive is empty: {zip_path}")
        _check_raw_zip_names(
            zip_path, infos, getattr(archive, "start_dir", None)
        )
        files = {}
        for info in infos:
            name = info.filename
            if (
                not name
                or "\x00" in name
                or "\\" in name
                or name.startswith("/")
                or re.match(r"^[A-Za-z]:", name)
            ):
                die(f"unsafe path in archive {zip_path}: {name!r}")
            trimmed = name.rstrip("/")
            parts = trimmed.split("/") if trimmed else []
            if not parts or any(part in ("", ".", "..") for part in parts):
                die(f"unsafe path in archive {zip_path}: {name!r}")
            mode = info.external_attr >> 16
            file_type = stat.S_IFMT(mode)
            if stat.S_ISLNK(mode):
                die(
                    f"symlink entry is not allowed in archive {zip_path}: "
                    f"{name!r}"
                )
            if file_type not in (0, stat.S_IFREG, stat.S_IFDIR):
                die(f"unsupported entry type in archive {zip_path}: {name!r}")
            if info.is_dir():
                continue
            if file_type == stat.S_IFDIR:
                die(f"invalid directory entry in archive {zip_path}: {name!r}")
            if name in files:
                die(f"duplicate entry in archive {zip_path}: {name!r}")
            files[name] = info.file_size
        try:
            bad_member = archive.testzip()
        except (
            zipfile.BadZipFile,
            OSError,
            RuntimeError,
            zlib.error,
            EOFError,
        ) as exc:
            die(f"corrupt zip archive {zip_path}: {exc}")
        if bad_member is not None:
            die(f"corrupt entry in archive {zip_path}: {bad_member}")

        expected = tuple(
            f"{abi}/{library}" for abi in abis for library in libraries
        )
        missing = [path for path in expected if path not in files]
        if missing:
            die(
                f"native debug symbols archive {zip_path} is missing expected "
                "symbol files: " + ", ".join(missing)
            )
        empty = [path for path in expected if files[path] <= 0]
        if empty:
            die(
                f"native debug symbols archive {zip_path} contains empty "
                "symbol files: " + ", ".join(empty)
            )
        non_elf = []
        for path in expected:
            try:
                with archive.open(path) as member:
                    header = member.read(len(ELF_MAGIC))
            except (
                zipfile.BadZipFile,
                OSError,
                RuntimeError,
                zlib.error,
                EOFError,
            ) as exc:
                die(f"corrupt entry {path} in archive {zip_path}: {exc}")
            if header != ELF_MAGIC:
                non_elf.append(path)
        if non_elf:
            die(
                f"native debug symbols archive {zip_path} contains non-ELF "
                "symbol files: " + ", ".join(non_elf)
            )
    return abis, expected


def download_release_symbols(gh_bin, tag, repo, dest_dir, cwd=SRC_ROOT):
    """Downloads `tntmux-X.Y.Z-native-debug-symbols.zip` from release `tag`."""
    version = tag[1:]
    asset = f"tntmux-{version}-native-debug-symbols.zip"
    cmd = [
        gh_bin,
        "release",
        "download",
        tag,
        "--pattern",
        asset,
        "--dir",
        str(dest_dir),
    ]
    if repo:
        cmd.extend(["--repo", repo])
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(cwd),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except OSError as exc:
        die(f"could not run {gh_bin}: {exc}")
    if proc.returncode != 0:
        detail = (
            proc.stderr.strip()
            or proc.stdout.strip()
            or f"exit {proc.returncode}"
        )
        die(
            f"could not download {asset} from release {tag}: {detail} "
            "(check `gh auth status` and that the release holds that asset)"
        )
    downloaded = Path(dest_dir) / asset
    if not downloaded.is_file():
        die(
            f"gh release download succeeded but {asset} is missing in "
            f"{dest_dir}"
        )
    return downloaded


def build_sentry_env(org=None, project=None, base_env=None):
    """Builds the environment for `sentry-cli` subprocesses.

    `sentry-cli info` reads `SENTRY_ORG` and `SENTRY_PROJECT` from the
    environment rather than accepting `--org` or `--project` flags.
    """
    env = dict(os.environ if base_env is None else base_env)
    if org:
        env["SENTRY_ORG"] = org
    if project:
        env["SENTRY_PROJECT"] = project
    return env


def check_sentry_auth(sentry_cli, sentry_env):
    """Runs `sentry-cli info` and fails closed when unauthenticated."""
    try:
        proc = subprocess.run(
            [sentry_cli, "info"],
            env=sentry_env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except OSError as exc:
        die(f"could not run {sentry_cli}: {exc}")
    combined = f"{proc.stdout}\n{proc.stderr}"
    if proc.returncode != 0:
        detail = (
            proc.stderr.strip()
            or proc.stdout.strip()
            or f"exit {proc.returncode}"
        )
        die(
            f"sentry-cli info failed ({detail}); authenticate with "
            "SENTRY_AUTH_TOKEN, `sentry-cli login`, or ~/.sentryclirc"
        )
    if (
        not combined.strip()
        or re.search(
            r"(?im)^\s*Method:\s*(?:None|\(none\)|Unauthorized|)\s*$", combined
        )
        or re.search(
            r"(?im)\b(?:unauthenticated|not authenticated|no authentication)\b",
            combined,
        )
    ):
        die(
            "sentry-cli is not authenticated; set SENTRY_AUTH_TOKEN, run "
            "`sentry-cli login`, or configure ~/.sentryclirc"
        )


def upload_symbols(
    sentry_cli, zip_path, sentry_env, org=None, project=None, dry_run=False
):
    """Runs `sentry-cli debug-files upload` on the validated symbols archive."""
    cmd = [sentry_cli, "debug-files", "upload"]
    if org:
        cmd.extend(["--org", org])
    if project:
        cmd.extend(["--project", project])
    cmd.append("--no-upload" if dry_run else "--wait")
    # Preserve the caller's `.zip` path (including symlinks) because
    # `sentry-cli` only unpacks archives with a lowercase `.zip` extension.
    cmd.extend(["--", os.path.abspath(str(zip_path))])
    try:
        proc = subprocess.run(cmd, env=sentry_env)
    except OSError as exc:
        die(f"could not run {sentry_cli}: {exc}")
    if proc.returncode != 0:
        action = "dry-run verification" if dry_run else "upload"
        die(f"sentry-cli debug-files {action} failed (exit {proc.returncode})")


def _validate_slug(value, flag):
    cleaned = value.strip()
    if not cleaned or cleaned.startswith("-"):
        die(f"invalid {flag} value: {value!r}", code=2)
    return cleaned


def resolve_slug(explicit, env_name, flag, default, env=None):
    """Resolves a Sentry slug from flag, environment variable, or default."""
    if explicit is not None:
        return _validate_slug(explicit, flag)
    source = os.environ if env is None else env
    env_val = source.get(env_name)
    if env_val is not None and env_val.strip():
        return _validate_slug(env_val, env_name)
    return default


def build_parser():
    """Creates the command-line argument parser."""
    parser = argparse.ArgumentParser(
        prog=PROG,
        description=__doc__.strip(),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "tag",
        nargs="?",
        metavar="TAG",
        help="release tag vX.Y.Z to download native debug symbols from via gh",
    )
    parser.add_argument(
        "--file",
        dest="file_path",
        metavar="PATH",
        help="path to a local native-debug-symbols zip archive (skips gh)",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="validate the archive and run sentry-cli with --no-upload",
    )
    parser.add_argument(
        "--org",
        metavar="ORG",
        help=(
            "Sentry organization slug "
            f"(defaults to SENTRY_ORG or '{DEFAULT_SENTRY_ORG}')"
        ),
    )
    parser.add_argument(
        "--project",
        metavar="PROJECT",
        help=(
            "Sentry project slug "
            f"(defaults to SENTRY_PROJECT or '{DEFAULT_SENTRY_PROJECT}')"
        ),
    )
    parser.add_argument(
        "--repo",
        metavar="OWNER/REPO",
        help="GitHub repository for gh release download",
    )
    parser.add_argument(
        "--gh",
        dest="gh_bin",
        metavar="PATH",
        help="path to gh executable (defaults to TNTMUX_GH, PATH, or signing tools)",
    )
    parser.add_argument(
        "--sentry-cli",
        dest="sentry_cli_bin",
        metavar="PATH",
        help="path to sentry-cli executable (defaults to TNTMUX_SENTRY_CLI or PATH)",
    )
    return parser


def _process_archive(zip_path, sentry_cli, sentry_env, org, project, dry_run):
    abis, expected = validate_symbols_zip(zip_path, root=SRC_ROOT)
    print(
        f"{PROG}: validated {len(expected)} native debug symbol files for "
        f"ABIs: {', '.join(abis)}",
        file=sys.stderr,
    )
    check_sentry_auth(sentry_cli, sentry_env)
    upload_symbols(
        sentry_cli,
        zip_path,
        sentry_env,
        org=org,
        project=project,
        dry_run=dry_run,
    )
    if dry_run:
        print(
            f"{PROG}: dry run: verified {zip_path.name} with sentry-cli "
            "(--no-upload); nothing uploaded.",
            file=sys.stderr,
        )
    else:
        print(
            f"{PROG}: uploaded and verified native debug symbols from "
            f"{zip_path.name} ({', '.join(abis)}).",
            file=sys.stderr,
        )


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(sys.argv[1:] if argv is None else argv)

    if args.tag is not None and args.file_path is not None:
        parser.error("pass either TAG or --file, not both")
    if args.tag is None and args.file_path is None:
        parser.error("pass a release tag vX.Y.Z or --file PATH")
    if args.file_path is not None and args.repo is not None:
        parser.error("--repo cannot be used with --file")

    org = resolve_slug(args.org, "SENTRY_ORG", "--org", DEFAULT_SENTRY_ORG)
    project = resolve_slug(
        args.project, "SENTRY_PROJECT", "--project", DEFAULT_SENTRY_PROJECT
    )
    repo = None
    if args.repo is not None:
        repo = args.repo.strip()
        if not REPO_RE.match(repo):
            die(
                f"invalid --repo value {args.repo!r}: expected OWNER/REPO",
                code=2,
            )

    if args.tag is not None and not TAG_RE.match(args.tag):
        die(f"invalid release tag {args.tag!r}: expected vX.Y.Z", code=2)

    local_zip = None
    if args.file_path is not None:
        if not args.file_path.strip():
            die("invalid --file value: path cannot be empty", code=2)
        local_zip = Path(args.file_path)
        if local_zip.suffix != ".zip":
            die(
                "native debug symbols archive must have a lowercase .zip "
                f"suffix (required by sentry-cli): {local_zip}",
                code=2,
            )
        if not local_zip.is_file():
            die(
                "native debug symbols archive does not exist or is not a "
                f"regular file: {local_zip}"
            )

    sentry_cli = resolve_sentry_cli(explicit=args.sentry_cli_bin)
    sentry_env = build_sentry_env(org=org, project=project)

    if local_zip is not None:
        _process_archive(
            local_zip, sentry_cli, sentry_env, org, project, args.dry_run
        )
        return 0

    gh_bin = resolve_gh(explicit=args.gh_bin)
    with tempfile.TemporaryDirectory(prefix="upload-sentry-symbols.") as tmp:
        downloaded = download_release_symbols(
            gh_bin, args.tag, repo, Path(tmp), cwd=SRC_ROOT
        )
        _process_archive(
            downloaded, sentry_cli, sentry_env, org, project, args.dry_run
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
