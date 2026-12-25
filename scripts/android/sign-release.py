#!/usr/bin/env python3
"""Sign a draft release's APK with the release key on the maintainer's Mac.

draft-release.py drafts vX.Y.Z with tntmux-X.Y.Z-unsigned.apk, built on a
machine that never holds the key. Run this from a checkout of the repository.
In order, it:
  1. installs its pinned tools (`scripts/toolchain/pins.py`) into
     TNTMUX_SIGNING_TOOLS, each checked by SHA-256: Temurin's JDK and gh for
     macOS on Apple silicon, and apksigner's jar from the Android build-tools
     zip build-apk.py uses;
  2. checks that the release key's certificate is the one docs/releasing.md
     records;
  3. downloads the draft's unsigned APK and checks it against the SHA-256 in
     the draft's notes;
  4. asks, then signs it and checks that its one signer is the release key;
  5. uploads it as tntmux-X.Y.Z.apk, rewrites the notes' signing trailer with
     its SHA-256 and the certificate's, and deletes the unsigned APK.

A run interrupted in step 5 can be run again to finish; a finished draft is
refused. Nothing here publishes: review the draft on GitHub and publish it.

--dry-run stops after step 4's check, without asking, and changes nothing on
GitHub. --tools runs step 1 alone, then reports whether gh is signed in.

Compatible with macOS's system Python 3.9. Needs curl, tar, and unzip.

Usage:
  scripts/android/sign-release.py [--dry-run] vX.Y.Z
  scripts/android/sign-release.py --tools
"""

import hashlib
import importlib.util
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

PROG = Path(sys.argv[0]).name
SRC_ROOT = Path(__file__).resolve().parents[2]
ALIAS = "tntmux"
# draft-release.py writes the signing trailer after this line.
MARKER = "<!-- signing -->"
TAG_RE = re.compile(r"\Av[0-9]+\.[0-9]+\.[0-9]+\Z")
CERT_RE = re.compile(r"\A([0-9A-F]{2}:){31}[0-9A-F]{2}\Z")


def die(message):
    print(f"{PROG}: {message}", file=sys.stderr)
    raise SystemExit(1)


def usage():
    print(f"usage: {PROG} [--dry-run] vX.Y.Z | {PROG} --tools", file=sys.stderr)
    raise SystemExit(2)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


_PINS_MOD = None


def load_pins():
    """Loads `scripts/toolchain/pins.py` from `SRC_ROOT`."""
    global _PINS_MOD
    if _PINS_MOD is None:
        pins_path = SRC_ROOT / "scripts/toolchain/pins.py"
        try:
            spec = importlib.util.spec_from_file_location(
                "tntmux_toolchain_pins", pins_path
            )
            if spec is None or spec.loader is None:
                die(f"could not load {pins_path}")
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            _PINS_MOD = mod
        except SystemExit:
            raise
        except Exception as exc:
            die(f"could not load {pins_path}: {exc}")
    return _PINS_MOD


def read_pin(field, name):
    """Returns one field from `scripts/toolchain/pins.py`'s `ARCHIVE_PINS`."""
    pin = load_pins().ARCHIVE_PINS.get(name, {})
    val = pin.get(field)
    return val.strip() if isinstance(val, str) else ""


def check_platform(name):
    """Refuses macOS-only pins on any host other than macOS on Apple silicon."""
    if name.endswith("-mac"):
        sys_name = subprocess.check_output(["uname", "-s"], text=True).strip()
        machine = subprocess.check_output(["uname", "-m"], text=True).strip()
        if f"{sys_name} {machine}" != "Darwin arm64":
            die(
                f"{name} is pinned for macOS on Apple silicon only, "
                f"not {sys_name} {machine} (refusing)"
            )


def fetch_pin(name, tools_dir):
    """Fetches and verifies a pinned archive into tools_dir/.downloads."""
    url = read_pin("url", name)
    sha = read_pin("sha256", name)
    filename = read_pin("file", name)
    if not (url and sha and filename):
        die(f"no pin recorded for {name} (refusing)")
    if not url.startswith("https://"):
        die(f"{name}'s pinned URL is not https (refusing)")
    dst = tools_dir / ".downloads" / filename
    if dst.is_file() and sha256_file(dst) == sha:
        return dst
    dst.unlink(missing_ok=True)
    print(f"{PROG}: fetching {url}", file=sys.stderr)
    tmp = dst.parent / f"{filename}.tmp.{os.getpid()}"
    try:
        proc = subprocess.run(
            [
                "curl",
                "-fsSL",
                "--proto",
                "=https",
                "--proto-redir",
                "=https",
                "--tlsv1.2",
                "--retry",
                "3",
                "-o",
                str(tmp),
                url,
            ]
        )
        if proc.returncode != 0:
            tmp.unlink(missing_ok=True)
            die(f"could not fetch {url}")
        if sha256_file(tmp) != sha:
            tmp.unlink(missing_ok=True)
            die(f"SHA-256 mismatch for {name} (download removed; refusing)")
        os.replace(tmp, dst)
    except OSError:
        tmp.unlink(missing_ok=True)
        die(f"could not keep {dst}")
    return dst


def archive_entries(archive):
    """Lists every entry name in a .zip or .tar.gz archive."""
    name = str(archive)
    if name.endswith(".zip"):
        cmd = ["unzip", "-Z1", name]
    elif name.endswith(".tar.gz"):
        cmd = ["tar", "-tf", name]
    else:
        die(f"unknown archive type: {name}")
    proc = subprocess.run(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        return None
    return proc.stdout.splitlines()


def bad_archive_entries(entries, top):
    """Returns up to three entries that escape top or traverse parents."""
    bad = []
    parent_re = re.compile(r"(^|/)\.\.(/|$)")
    for entry in entries:
        if entry.startswith("/") or parent_re.search(entry):
            bad.append(entry)
        elif (
            entry != top
            and entry != f"{top}/"
            and not entry.startswith(f"{top}/")
        ):
            bad.append(entry)
        if len(bad) >= 3:
            break
    return bad


def install_archive(name, dest, tool_rel, expected_version, flag, tools_dir):
    """Unpacks a pinned archive and verifies its tool's reported version."""
    sha = read_pin("sha256", name)
    top = read_pin("top", name)
    if not sha or not expected_version:
        die(f"no pin recorded for {name} (refusing)")
    stamp = tools_dir / ".stamps" / name
    if dest.exists() and stamp.is_file():
        if stamp.read_text(encoding="utf-8", errors="replace").strip() == sha:
            return
    check_platform(name)
    if not top or top in (".", "..") or "/" in top:
        die(f"{name}: no single top-level directory pinned (refusing)")
    archive = fetch_pin(name, tools_dir)
    entries = archive_entries(archive)
    if entries is None:
        die(f"{name}: could not list {archive}")
    bad = bad_archive_entries(entries, top)
    if bad:
        die(
            f"{name}: archive entries outside '{top}': {' '.join(bad)} (refusing)"
        )
    print(f"{PROG}: installing {name}", file=sys.stderr)
    unpack = Path(tempfile.mkdtemp(prefix=".unpack.", dir=str(tools_dir)))
    try:
        extract_dir = unpack / "x"
        extract_dir.mkdir()
        if str(archive).endswith(".zip"):
            subprocess.run(
                ["unzip", "-q", str(archive), "-d", str(extract_dir)],
                check=True,
            )
        else:
            subprocess.run(
                ["tar", "-xf", str(archive), "-C", str(extract_dir)], check=True
            )
        # Check where it was unpacked so a wrong build never replaces the old one.
        tool_path = extract_dir / top / tool_rel
        try:
            probe = subprocess.run(
                [str(tool_path), flag],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
        except OSError:
            die(f"{name}: its {tool_rel} does not run")
        if probe.returncode != 0:
            die(f"{name}: its {tool_rel} does not run")
        if expected_version not in probe.stdout:
            die(f"{name}: its {tool_rel} is not {expected_version}")
        stamp.unlink(missing_ok=True)
        if dest.is_dir() and not dest.is_symlink():
            shutil.rmtree(dest)
        else:
            dest.unlink(missing_ok=True)
        shutil.move(str(extract_dir / top), str(dest))
        stamp.write_text(f"{sha}\n", encoding="utf-8")
    finally:
        shutil.rmtree(unpack, ignore_errors=True)


def install_apksigner(tools_dir):
    """Extracts apksigner.jar from the pinned build-tools zip."""
    sha = read_pin("sha256", "build-tools")
    top = read_pin("top", "build-tools")
    if not sha or not top:
        die("no pin recorded for build-tools (refusing)")
    dest = tools_dir / "apksigner.jar"
    stamp = tools_dir / ".stamps/build-tools"
    if dest.is_file() and stamp.is_file():
        if stamp.read_text(encoding="utf-8", errors="replace").strip() == sha:
            return
    archive = fetch_pin("build-tools", tools_dir)
    print(f"{PROG}: installing apksigner from build-tools", file=sys.stderr)
    stamp.unlink(missing_ok=True)
    tmp = tools_dir / "apksigner.jar.tmp"
    proc = subprocess.run(
        ["unzip", "-p", str(archive), f"{top}/lib/apksigner.jar"],
        stdout=subprocess.PIPE,
    )
    if proc.returncode != 0:
        tmp.unlink(missing_ok=True)
        die(f"build-tools: no {top}/lib/apksigner.jar")
    tmp.write_bytes(proc.stdout)
    os.replace(tmp, dest)
    stamp.write_text(f"{sha}\n", encoding="utf-8")


def confirm(prompt):
    print(f"{prompt} [y/N] ", end="", file=sys.stderr, flush=True)
    try:
        answer = input()
    except EOFError:
        answer = ""
    if answer not in ("y", "Y", "yes"):
        die("stopped; nothing changed")


def check_signed(java_bin, apksigner_jar, apk_path, expected_digest):
    """Verifies APK v2 or v3 signature and ensures only the release key signed it."""
    proc = subprocess.run(
        [
            str(java_bin),
            "-jar",
            str(apksigner_jar),
            "verify",
            "-v",
            "--print-certs",
            str(apk_path),
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if proc.returncode != 0:
        die(f"{apk_path} does not verify")
    lines = proc.stdout.splitlines()
    scheme_re = re.compile(
        r"\AVerified using v[23] scheme \(APK Signature Scheme v[23]\): true\Z"
    )
    if not any(scheme_re.match(line) for line in lines):
        die(f"{apk_path} has no v2 or v3 signature")
    signer_re = re.compile(r"^.*[Ss]igner.* certificate SHA-256 digest: (.*)$")
    signers = sorted(
        {
            match.group(1).strip()
            for line in lines
            for match in (signer_re.match(line),)
            if match
        }
    )
    if signers != [expected_digest]:
        die(f"{apk_path} is not signed by the release key alone")


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    mode = "sign"
    if args and args[0] == "--dry-run":
        mode = "dry-run"
        args.pop(0)
    elif args and args[0] == "--tools":
        mode = "tools"
        args.pop(0)
    elif args in (["-h"], ["--help"]):
        print(__doc__.strip())
        return 0

    tag = ""
    if mode == "tools":
        if args:
            usage()
    else:
        if len(args) != 1 or not TAG_RE.match(args[0]):
            usage()
        tag = args[0]

    version = tag[1:] if tag.startswith("v") else tag
    os.chdir(SRC_ROOT)

    key_dir = Path(
        os.environ.get("TNTMUX_RELEASE_KEY_DIR")
        or str(Path.home() / ".local/share/tntmux/release-key")
    )
    tools_dir = Path(
        os.environ.get("TNTMUX_SIGNING_TOOLS")
        or str(
            Path(
                os.environ.get("XDG_CACHE_HOME") or str(Path.home() / ".cache")
            )
            / "tntmux/signing-tools"
        )
    )
    unsigned = f"tntmux-{version}-unsigned.apk"
    signed = f"tntmux-{version}.apk"

    # 1. Install the pinned tools.
    (tools_dir / ".stamps").mkdir(parents=True, exist_ok=True)
    (tools_dir / ".downloads").mkdir(parents=True, exist_ok=True)
    for leftover in tools_dir.glob(".unpack.*"):
        shutil.rmtree(leftover, ignore_errors=True)
    for leftover in (tools_dir / ".downloads").glob("*.tmp.*"):
        leftover.unlink(missing_ok=True)

    jdk_path = read_pin("path", "jdk-mac")
    gh_path = read_pin("path", "gh-mac")
    if not jdk_path or not gh_path:
        die("no install path recorded for signing tools (refusing)")
    jdk_root = tools_dir / jdk_path
    gh_root = tools_dir / gh_path
    jdk_home = jdk_root / "Contents/Home"
    java_bin = jdk_home / "bin/java"
    keytool_bin = jdk_home / "bin/keytool"
    gh_bin = gh_root / "bin/gh"

    install_archive(
        "jdk-mac",
        jdk_root,
        "Contents/Home/bin/java",
        read_pin("version", "jdk-mac"),
        "-version",
        tools_dir,
    )
    install_archive(
        "gh-mac",
        gh_root,
        "bin/gh",
        f"gh version {read_pin('version', 'gh-mac')} ",
        "--version",
        tools_dir,
    )
    install_apksigner(tools_dir)
    apksigner_jar = tools_dir / "apksigner.jar"

    if mode == "tools":
        auth = subprocess.run(
            [
                str(gh_bin),
                "auth",
                "status",
                "--hostname",
                "github.com",
                "--active",
            ],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if auth.returncode == 0:
            print(
                f"{PROG}: the tools are installed in {tools_dir}, and gh is signed in",
                file=sys.stderr,
            )
        else:
            print(
                f"{PROG}: the tools are installed in {tools_dir}; "
                f"sign gh in with: {gh_bin} auth login",
                file=sys.stderr,
            )
        return 0

    # 2. Verify the release key matches docs/releasing.md.
    releasing_lines = (
        (SRC_ROOT / "docs/releasing.md")
        .read_text(encoding="utf-8")
        .splitlines()
    )
    certs = [line for line in releasing_lines if CERT_RE.match(line)]
    if len(certs) != 1:
        die("docs/releasing.md must record exactly one certificate fingerprint")
    cert = certs[0]
    digest = cert.replace(":", "").lower()

    keystore = key_dir / "release.jks"
    password_file = key_dir / "password"
    if not (keystore.is_file() and password_file.is_file()):
        die(f"no release key in {key_dir}")
    kt = subprocess.run(
        [
            str(keytool_bin),
            "-list",
            "-v",
            "-keystore",
            str(keystore),
            "-storepass:file",
            str(password_file),
            "-alias",
            ALIAS,
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if kt.returncode != 0:
        die(f"could not read the key {ALIAS} in {key_dir}")
    sha_matches = [
        line.split("SHA256: ", 1)[1].strip().replace(":", "").lower()
        for line in kt.stdout.splitlines()
        if re.match(r"^\s*SHA256: ", line)
    ]
    key_digest = "\n".join(sha_matches)
    if key_digest != digest:
        die(
            f"the key {ALIAS} in {key_dir} is not the release key docs/releasing.md records"
        )

    # 3. Inspect the draft release.
    auth = subprocess.run(
        [str(gh_bin), "auth", "status", "--hostname", "github.com", "--active"],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if auth.returncode != 0:
        die(
            f"gh is not signed in to github.com; sign it in with: {gh_bin} auth login"
        )

    def gh_view(field, query, error_message=None):
        proc = subprocess.run(
            [str(gh_bin), "release", "view", tag, "--json", field, "-q", query],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if proc.returncode != 0:
            if error_message:
                die(error_message)
            detail = proc.stderr.strip() or f"exit {proc.returncode}"
            die(f"could not read {field} for {tag}: {detail}")
        return proc.stdout

    if (
        gh_view(
            "isDraft", ".isDraft", error_message=f"no release {tag}"
        ).strip()
        != "true"
    ):
        die(f"{tag} is published; only a draft is signed")

    commit = gh_view("targetCommitish", ".targetCommitish").strip()
    assets = set(gh_view("assets", ".assets[].name").splitlines())
    body = gh_view("body", ".body").replace("\r", "")
    url = gh_view("url", ".url").strip()

    if unsigned not in assets:
        die(
            f"{tag} has no {unsigned}: it's signed already, or draft-release.py didn't draft it"
        )

    body_lines = body.splitlines()
    trailer_lines = []
    seen_marker = False
    for line in body_lines:
        if seen_marker:
            trailer_lines.append(line)
        elif line == MARKER:
            seen_marker = True
    if not trailer_lines:
        die(f"{tag}'s notes have no signing trailer ({MARKER})")

    want_re = re.compile(r"\A- Unsigned APK SHA-256: `([0-9a-f]{64})`.*\Z")
    done_re = re.compile(r"\A- APK SHA-256: `([0-9a-f]{64})`\Z")
    code_re = re.compile(r"\A- Version code: ([0-9]+)\Z")

    wants = [
        m.group(1)
        for line in trailer_lines
        for m in (want_re.match(line),)
        if m
    ]
    dones = [
        m.group(1)
        for line in trailer_lines
        for m in (done_re.match(line),)
        if m
    ]
    codes = [
        m.group(1)
        for line in trailer_lines
        for m in (code_re.match(line),)
        if m
    ]
    code = codes[0] if codes else "unknown"

    with tempfile.TemporaryDirectory(prefix="sign-release.") as work_str:
        work = Path(work_str)
        if not wants:
            # A run stopped between rewriting the notes and deleting the unsigned APK.
            if len(dones) != 1 or signed not in assets:
                die(f"{tag}'s trailer names no unsigned APK's SHA-256")
            done_sha = dones[0]
            subprocess.run(
                [
                    str(gh_bin),
                    "release",
                    "download",
                    tag,
                    "--pattern",
                    signed,
                    "--dir",
                    str(work),
                ],
                check=True,
            )
            if sha256_file(work / signed) != done_sha:
                die(
                    f"{signed}'s SHA-256 is not the one the draft's notes record"
                )
            check_signed(java_bin, apksigner_jar, work / signed, digest)
            if mode == "dry-run":
                print(
                    f"{PROG}: dry run: {tag} is signed; deleting {unsigned} would finish it",
                    file=sys.stderr,
                )
                return 0
            confirm(f"{url} is signed. Delete {unsigned} to finish?")
            subprocess.run(
                [
                    str(gh_bin),
                    "release",
                    "delete-asset",
                    tag,
                    unsigned,
                    "--yes",
                ],
                check=True,
            )
            print(
                f"{PROG}: signed {tag}; {signed}'s SHA-256: {done_sha}. "
                "Review the draft on GitHub, then publish it.",
                file=sys.stderr,
            )
            return 0

        if len(wants) != 1:
            die(f"{tag}'s trailer names more than one unsigned APK")
        want_sha = wants[0]
        subprocess.run(
            [
                str(gh_bin),
                "release",
                "download",
                tag,
                "--pattern",
                unsigned,
                "--dir",
                str(work),
            ],
            check=True,
        )
        if sha256_file(work / unsigned) != want_sha:
            die(
                f"{unsigned}'s SHA-256 is not the one the draft's notes record (refusing)"
            )

        # 4. Sign the APK.
        print(
            f"{PROG}: {url} ({tag}), versionCode {code}, built from {commit}",
            file=sys.stderr,
        )
        print(
            f"{PROG}: the unsigned APK's SHA-256 is {want_sha}; "
            "check it's the one draft-release.py printed",
            file=sys.stderr,
        )
        if mode != "dry-run":
            confirm(
                f"Sign {unsigned} with the release key, and upload it to the draft?"
            )

        subprocess.run(
            [
                str(java_bin),
                "-jar",
                str(apksigner_jar),
                "sign",
                "--ks",
                str(keystore),
                "--ks-key-alias",
                ALIAS,
                "--ks-pass",
                f"file:{password_file}",
                "--out",
                str(work / signed),
                str(work / unsigned),
            ],
            check=True,
        )
        check_signed(java_bin, apksigner_jar, work / signed, digest)
        signed_sha = sha256_file(work / signed)
        if mode == "dry-run":
            print(
                f"{PROG}: dry run: {signed} is signed by the release key "
                f"(SHA-256 {signed_sha}); nothing uploaded",
                file=sys.stderr,
            )
            return 0

        # 5. Update the draft in an order that never leaves it without an APK.
        subprocess.run(
            [
                str(gh_bin),
                "release",
                "upload",
                tag,
                str(work / signed),
                "--clobber",
            ],
            check=True,
        )
        new_lines = []
        in_trailer = False
        for line in body_lines:
            if in_trailer and line.startswith("- Unsigned APK SHA-256: "):
                new_lines.append(f"- APK SHA-256: `{signed_sha}`")
                new_lines.append(f"- Signing certificate SHA-256: `{cert}`")
                continue
            if line == MARKER:
                in_trailer = True
            new_lines.append(line)
        notes_file = work / "notes.md"
        notes_file.write_text("\n".join(new_lines) + "\n", encoding="utf-8")
        subprocess.run(
            [
                str(gh_bin),
                "release",
                "edit",
                tag,
                "--notes-file",
                str(notes_file),
            ],
            check=True,
        )
        subprocess.run(
            [str(gh_bin), "release", "delete-asset", tag, unsigned, "--yes"],
            check=True,
        )
        print(
            f"{PROG}: signed {tag}; {signed}'s SHA-256: {signed_sha}. "
            "Review the draft on GitHub, then publish it.",
            file=sys.stderr,
        )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
