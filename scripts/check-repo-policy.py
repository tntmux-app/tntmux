#!/usr/bin/env python3
"""Fail (exit 1) if repository policy is violated.

Checks AGENTS.md, docs/practices/dependencies.md, and docs/ci.md. Runs in CI
and should pass before any merge.

Enforced here:
  CI runners: every workflow job runs on a GitHub-hosted ubuntu-24.04 or macos-15 runner
  the Gboard trace build's logging (scripts/android/gboard-trace.py) is never committed
  dependencies: workflow container images and Docker actions are pinned by digest (zizmor's
          unpinned-uses, in scripts/ci/check-workflows.sh, pins every other action by commit)
  dependencies: Rust deps are pinned — Cargo.lock exists and is committed when a
          Cargo.toml exists; no "*" version requirements
  dependencies: git submodules use https:// URLs and are checked out at exactly
          the pinned commit recorded in the index
  dependencies: android/ Gradle projects are dependency-locked with committed
          lockfiles + sha256 verification metadata; the Gradle
          wrapper pins the Gradle distribution; native
          termlib builds pin exact NDK and CMake SDK package versions
  dependencies: the toolchains a machine with none installs (scripts/toolchain/pins.py)
          have https URLs, SHA-256s and exact versions
  dependencies: no download runs unverified, and no package installs globally
  no tracked file's name carries a planning code
  each Markdown doc stays within 400 lines, or within its length at the base

Enforced at review time (not scriptable cheaply): the 3-day cooling-off
period for new dependency versions, and vetting of new dependencies.
Extend this script whenever a new dependency kind enters the repo (docs/practices/dependencies.md).
"""

import hashlib
import importlib.util
import os
from pathlib import Path
import re
import subprocess
import sys

PROG = Path(sys.argv[0]).name
ROOT = Path(__file__).resolve().parents[1]
ZERO_SHA = "0" * 40
DOC_BUDGET = 400

viol = 0


def err(message):
    global viol
    print(f"{PROG}: POLICY: {message}", file=sys.stderr)
    viol = 1


def sha256_of(path):
    target = Path(path)
    if not target.is_file():
        return ""
    digest = hashlib.sha256()
    with target.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run_git(*args, stdin_bytes=None):
    return subprocess.run(
        ["git", *args],
        cwd=ROOT,
        input=stdin_bytes,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )


def git_tracked(path):
    return (
        run_git("ls-files", "--error-unmatch", "--", str(path)).returncode == 0
    )


def run_python_check(script, *args):
    proc = subprocess.run([sys.executable, str(script), *args], cwd=ROOT)
    return proc.returncode == 0


def workflows(directory):
    base = ROOT / directory
    if not base.is_dir():
        return []
    found = []
    for path in sorted(base.rglob("*")):
        if path.is_file() and path.suffix in (".yml", ".yaml"):
            found.append(path.relative_to(ROOT))
    return found


def find_bad_lines(files, line_pattern, is_bad):
    compiled = re.compile(line_pattern)
    hits = []
    for rel in files:
        text = (ROOT / rel).read_text(encoding="utf-8", errors="replace")
        for lineno, line in enumerate(text.splitlines(), 1):
            if compiled.search(line) and is_bad(line):
                hits.append(f"{rel}:{lineno}:{line}")
    return hits


def unpinned_workflow_images(files):
    """Returns container images and Docker actions not pinned by digest."""
    image_re = re.compile(r"^\s*(?:image|container):\s+([^\s#]+)")
    docker_re = re.compile(
        r"(?:^|[^A-Za-z0-9_-])uses:\s*[\"']?(docker://[^\]\[\s#,}\"']+)"
    )
    digest_re = re.compile(r"@sha256:[0-9a-f]{64}$")
    unpinned = []
    for rel in files:
        text = (ROOT / rel).read_text(encoding="utf-8", errors="replace")
        for line in text.splitlines():
            refs = []
            match = image_re.search(line)
            if match:
                refs.append(match.group(1))
            for dmatch in docker_re.finditer(line):
                refs.append(dmatch.group(1))
            for ref in refs:
                cleaned = ref.replace('"', "").replace("'", "")
                if not digest_re.search(cleaned):
                    unpinned.append(cleaned)
    return unpinned


def find_named(pattern, skip_dirs):
    found = []
    for dirpath, dirnames, filenames in os.walk(ROOT):
        rel_dir = Path(dirpath).relative_to(ROOT)
        dirnames[:] = sorted(
            d for d in dirnames if (rel_dir / d).as_posix() not in skip_dirs
        )
        for name in sorted(filenames):
            if re.match(pattern, name):
                found.append(rel_dir / name)
    return found


def read_catalog_version(alias):
    """Reads one exact version from `android/gradle/libs.versions.toml`."""
    catalog = ROOT / "android/gradle/libs.versions.toml"
    if not catalog.is_file():
        return None
    in_versions = False
    found = []
    for line in catalog.read_text(
        encoding="utf-8", errors="replace"
    ).splitlines():
        if re.match(r"^\s*\[", line):
            in_versions = bool(re.match(r"^\s*\[versions\]\s*(#.*)?$", line))
            continue
        if not in_versions or "=" not in line:
            continue
        key, _, rest = line.partition("=")
        if key.strip() != alias:
            continue
        match = re.match(r'^\s*"([0-9]+(?:\.[0-9]+)*)"\s*(#.*)?$', rest)
        if not match:
            return None
        found.append(match.group(1))
    pattern = (
        r"^[0-9]+$"
        if alias in ("android-compile-sdk", "android-compile-sdk-minor")
        else r"^[0-9]+\.[0-9]+\.[0-9]+$"
    )
    if len(found) != 1 or not re.match(pattern, found[0]):
        return None
    return found[0]


def load_toolchain_pins():
    """Loads `scripts/toolchain/pins.py` from `ROOT`; returns (mod, error)."""
    pins_path = ROOT / "scripts/toolchain/pins.py"
    try:
        spec = importlib.util.spec_from_file_location(
            "tntmux_fixture_toolchain_pins", pins_path
        )
        if spec is None or spec.loader is None:
            return None, "missing spec"
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod, None
    except Exception as exc:
        return None, str(exc)


def nonempty_str(mapping, key):
    val = mapping.get(key)
    return isinstance(val, str) and bool(val)


def valid_rel_install_path(rel_path, require_subdir=False):
    if not isinstance(rel_path, str) or not rel_path or rel_path.endswith("/"):
        return False
    parts = rel_path.split("/")
    if any(part in ("", ".", "..") for part in parts):
        return False
    if require_subdir and len(parts) < 2:
        return False
    return True


def long_docs(doc_paths, doc_base):
    """Returns messages for docs over `DOC_BUDGET` that grew since `doc_base`."""
    fork = None
    fork_failed = False
    renames = None
    problems = []
    for doc in doc_paths:
        target = ROOT / doc
        if not target.is_file():
            continue
        lines = target.read_bytes().count(b"\n")
        if lines <= DOC_BUDGET:
            continue
        if fork is None and not fork_failed:
            proc = run_git("merge-base", doc_base, "HEAD")
            if proc.returncode != 0:
                fork_failed = True
            else:
                fork = proc.stdout.decode("utf-8", errors="replace").strip()
        if fork_failed or not fork:
            problems.append(
                f"  {doc}: {lines} lines, and no base {doc_base} to compare with"
                " (set TNTMUX_PACKAGE_BASE_REF)"
            )
            continue
        show_proc = run_git("show", f"{fork}:{doc}")
        before = (
            show_proc.stdout.count(b"\n") if show_proc.returncode == 0 else 0
        )
        if before == 0:
            if renames is None:
                renames = {}
                diff_proc = run_git(
                    "diff",
                    "-z",
                    "-M",
                    "--name-status",
                    "--diff-filter=R",
                    fork,
                    "--",
                )
                if diff_proc.returncode == 0:
                    fields = [
                        f.decode("utf-8", errors="replace")
                        for f in diff_proc.stdout.split(b"\x00")
                        if f
                    ]
                    idx = 0
                    while idx + 2 < len(fields):
                        renames[fields[idx + 2]] = fields[idx + 1]
                        idx += 3
            old = renames.get(doc, "")
            if old and not old.startswith("docs/adr/"):
                attr_proc = run_git("check-attr", "export-ignore", "--", old)
                attr_out = attr_proc.stdout.decode(
                    "utf-8", errors="replace"
                ).strip()
                if not attr_out.endswith(": set"):
                    old_show = run_git("show", f"{fork}:{old}")
                    if old_show.returncode == 0:
                        before = old_show.stdout.count(b"\n")
        if lines > before:
            problems.append(f"  {doc}: {lines} lines, {before} at {doc_base}")
    return problems


def exported_docs():
    ls_proc = run_git(
        "ls-files", "-z", "--", "*.md", ":!docs/adr/**", ":!third_party/**"
    )
    if ls_proc.returncode != 0 or not ls_proc.stdout:
        return []
    attr_proc = run_git(
        "check-attr",
        "-z",
        "--stdin",
        "export-ignore",
        stdin_bytes=ls_proc.stdout,
    )
    if attr_proc.returncode != 0:
        return []
    parts = attr_proc.stdout.split(b"\x00")
    kept = []
    idx = 0
    while idx + 2 < len(parts):
        doc = parts[idx].decode("utf-8", errors="replace")
        val = parts[idx + 2].decode("utf-8", errors="replace")
        if doc and val != "set":
            kept.append(doc)
        idx += 3
    return kept


def main():
    os.chdir(ROOT)

    # --- workflows -----------------------------------------------------------
    wf = workflows(".github/workflows")
    if wf:
        # CI runners: every runs-on is pinned ubuntu-24.04 or macos-15 (GitHub-hosted):
        # no self-hosted runner, and no floating label such as ubuntu-latest or macos-latest.
        bad_runners = find_bad_lines(
            wf,
            r"^\s*runs-on:",
            lambda line: (
                not re.match(
                    r"^\s*runs-on:\s*(?:ubuntu-24\.04|macos-15)\s*(#.*)?$",
                    line,
                )
            ),
        )
        if bad_runners:
            err(
                "jobs must use runs-on: ubuntu-24.04 or macos-15 (docs/ci.md):\n"
                + "\n".join(bad_runners)
            )

        unpinned = unpinned_workflow_images(wf)
        if unpinned:
            err(
                "workflow container images and Docker actions must be pinned"
                " by digest (docs/practices/dependencies.md):\n"
                + "\n".join(unpinned)
            )
    else:
        print(f"{PROG}: no workflows found; runner and image checks skipped")

    # App package architecture is checked without Gradle, including
    # documentation-only PRs.
    if (ROOT / "android/app/src/main/kotlin").is_dir():
        if not (ROOT / "scripts/ci/package_cycles.py").is_file():
            err("app sources require scripts/ci/package_cycles.py")
        elif not run_python_check("scripts/ci/package_cycles.py"):
            err("app package cycle policy failed")

        if not run_python_check("scripts/ci/ui_strings.py"):
            err("Android UI string resource policy failed")

    # Module ownership is source policy too; do not require Gradle for this check.
    if (ROOT / "android/settings.gradle.kts").is_file():
        if not (ROOT / "scripts/ci/module_packages.py").is_file():
            err("Android modules require scripts/ci/module_packages.py")
        elif not run_python_check("scripts/ci/module_packages.py"):
            err("module package ownership policy failed")

        if not (ROOT / "scripts/ci/binding_consumers.py").is_file():
            err("Android builds require the binding consumer allowance check")
        elif not run_python_check("scripts/ci/binding_consumers.py"):
            err("binding consumer allowance policy failed")

    # --- cargo ---------------------------------------------------------------
    cargo_tomls = find_named(
        r"^Cargo\.toml$", {"target", ".ci", "third_party", ".git"}
    )
    if cargo_tomls:
        cargo_lock = ROOT / "Cargo.lock"
        if not cargo_lock.is_file():
            err(
                "Cargo.toml exists but Cargo.lock is missing"
                " (docs/practices/dependencies.md: pin all dependencies)"
            )
        elif not git_tracked("Cargo.lock"):
            err(
                "Cargo.lock exists but is not committed"
                " (docs/practices/dependencies.md: pin all dependencies)"
            )
        wild = find_bad_lines(cargo_tomls, r'"\*"', lambda _line: True)
        if wild:
            err(
                "wildcard version requirements are forbidden"
                " (docs/practices/dependencies.md):\n" + "\n".join(wild)
            )

        toolchain_toml = ROOT / "rust-toolchain.toml"
        if not toolchain_toml.is_file():
            err(
                "Cargo.toml exists but rust-toolchain.toml is missing"
                " (docs/practices/dependencies.md: pin the compiler)"
            )
        else:
            chan = ""
            for line in toolchain_toml.read_text(
                encoding="utf-8", errors="replace"
            ).splitlines():
                match = re.match(r'^\s*channel\s*=\s*"([^"]*)"', line)
                if match:
                    chan = match.group(1)
                    break
            if not re.match(r"^[0-9]+\.[0-9]+\.[0-9]+$", chan):
                err(
                    "rust-toolchain.toml must pin an exact X.Y.Z channel"
                    f" (docs/practices/dependencies.md), got: {chan or '<none>'}"
                )

        if not (ROOT / "deny.toml").is_file():
            err(
                "Cargo.toml exists but deny.toml is missing"
                " (docs/practices/dependencies.md: cargo deny config)"
            )

        has_patch_table = False
        if (ROOT / "Cargo.toml").is_file():
            has_patch_table = bool(
                re.search(
                    r"^\[patch\.",
                    (ROOT / "Cargo.toml").read_text(
                        encoding="utf-8", errors="replace"
                    ),
                    re.MULTILINE,
                )
            )
        if (ROOT / "patches").is_dir() or has_patch_table:
            if not (
                ROOT / "scripts/ci/source_patches.py"
            ).is_file() or not run_python_check(
                "scripts/ci/source_patches.py", "check"
            ):
                err(
                    "source patches must pass their integrity check"
                    " (docs/practices/dependencies.md)"
                )

        if not (ROOT / "scripts/ci/unsafe_policy.py").is_file():
            err(
                "Rust sources require scripts/ci/unsafe_policy.py (fail closed)"
            )
        elif not run_python_check("scripts/ci/unsafe_policy.py"):
            err(
                "unsafe code outside its reviewed exception"
                " (scripts/ci/unsafe_policy.py)"
            )
    else:
        print(f"{PROG}: no Cargo.toml found; cargo checks skipped")

    # --- git submodules ------------------------------------------------------
    if (ROOT / ".gitmodules").is_file():
        url_proc = run_git(
            "config", "--file", ".gitmodules", "--get-regexp", r"\.url$"
        )
        bad_urls = []
        for line in url_proc.stdout.decode(
            "utf-8", errors="replace"
        ).splitlines():
            parts = line.split(None, 1)
            if len(parts) == 2 and not parts[1].startswith("https://"):
                bad_urls.append(parts[1])
        if bad_urls:
            err(
                "submodule URLs must use https://"
                " (docs/practices/dependencies.md):\n" + "\n".join(bad_urls)
            )
        sub_proc = run_git("submodule", "status")
        bad_subs = [
            line
            for line in sub_proc.stdout.decode(
                "utf-8", errors="replace"
            ).splitlines()
            if line.startswith(("-", "+"))
        ]
        if bad_subs:
            err(
                "submodules must be initialized at the pinned commit"
                " (docs/practices/dependencies.md; run: git submodule update --init):\n"
                + "\n".join(bad_subs)
            )
    else:
        print(f"{PROG}: no .gitmodules found; submodule checks skipped")

    # --- container images / harness downloads --------------------------------
    dockerfiles = find_named(
        r"^Dockerfile", {"target", ".ci", "third_party", ".git"}
    )
    if dockerfiles:
        bad_from = find_bad_lines(
            dockerfiles,
            r"^\s*FROM\s",
            lambda line: not re.search(r"@sha256:[0-9a-f]{64}", line),
        )
        if bad_from:
            err(
                "Dockerfile FROM must be pinned by digest (@sha256:...)"
                " (docs/practices/dependencies.md):\n" + "\n".join(bad_from)
            )
    else:
        print(f"{PROG}: no Dockerfiles found; image checks skipped")

    if (ROOT / "scripts/harness/pins.sh").is_file():
        harness_script = r"""
. scripts/harness/pins.sh
for v in ${TNTMUX_HARNESS_TMUX_VERSIONS:-}; do
    sha=$(tntmux_harness_tmux_sha256 "$v" 2>/dev/null) || {
        echo "harness pins.sh: no SHA-256 pinned for tmux $v (docs/practices/dependencies.md)"
        continue
    }
    printf '%s' "$sha" | grep -qE '^[0-9a-f]{64}$' || echo "harness pins.sh: SHA-256 for tmux $v is not 64 hex chars (docs/practices/dependencies.md)"
    tntmux_harness_tmux_url "$v" | grep -q '^https://' || echo "harness pins.sh: URL for tmux $v must be https:// (docs/practices/dependencies.md)"
done
printf '%s' "${TNTMUX_HARNESS_BASE_IMAGE:-}" | grep -qE '@sha256:[0-9a-f]{64}$' || echo "harness pins.sh: base image must be digest-pinned (docs/practices/dependencies.md)"
"""
        proc = subprocess.run(
            ["bash", "-c", harness_script],
            cwd=ROOT,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        for line in proc.stdout.splitlines():
            if line:
                err(line)
        if proc.returncode != 0 and not proc.stdout.strip():
            err(
                "harness pins.sh: failed to load"
                " (docs/practices/dependencies.md)"
            )

    # --- JVM test-toolchain downloads ----------------------------------------
    if (ROOT / "scripts/jvm/pins.sh").is_file():
        jvm_script = r"""
. scripts/jvm/pins.sh || { echo "jvm pins.sh: cannot load the pinned versions (docs/practices/dependencies.md)"; exit; }
[ -n "${TNTMUX_JVM_DEPS:-}" ] || echo "jvm pins.sh: TNTMUX_JVM_DEPS is empty (docs/practices/dependencies.md)"
for dep in ${TNTMUX_JVM_DEPS:-}; do
    tntmux_jvm_sha256 "$dep" | grep -qE '^[0-9a-f]{64}$' || echo "jvm pins.sh: SHA-256 for $dep is not 64 hex chars (docs/practices/dependencies.md)"
    tntmux_jvm_url "$dep" | grep -q '^https://' || echo "jvm pins.sh: URL for $dep must be https:// (docs/practices/dependencies.md)"
    [ -n "$(tntmux_jvm_file "$dep")" ] || echo "jvm pins.sh: no file name pinned for $dep (docs/practices/dependencies.md)"
done
"""
        proc = subprocess.run(
            ["bash", "-c", jvm_script],
            cwd=ROOT,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        for line in proc.stdout.splitlines():
            if line:
                err(line)
        if proc.returncode != 0 and not proc.stdout.strip():
            err(
                "jvm pins.sh: cannot load the pinned versions"
                " (docs/practices/dependencies.md)"
            )

    # --- Android / Gradle wrapper pins ---------------------------------------
    if (ROOT / "scripts/android/pins.sh").is_file():
        wrapper = "android/gradle/wrapper"
        wrapper_files = [
            "android/gradlew",
            "android/gradlew.bat",
            "scripts/android/GradleWrapper.java",
            f"{wrapper}/gradle-wrapper.properties",
            f"{wrapper}/gradle-wrapper.jar",
        ]
        pin_script = r"""
. scripts/android/pins.sh
for file in "$@"; do
    printf '%s\t%s\n' "$file" "$(tntmux_gradle_wrapper_sha256 "$file")"
done
"""
        proc = subprocess.run(
            ["bash", "-c", pin_script, "-", *wrapper_files],
            cwd=ROOT,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        expected_hashes = {}
        for line in proc.stdout.splitlines():
            if "\t" in line:
                rel, digest = line.split("\t", 1)
                expected_hashes[rel] = digest.strip()
        for rel in wrapper_files:
            actual = sha256_of(ROOT / rel)
            if not actual or actual != expected_hashes.get(rel, ""):
                err(
                    f"android wrapper: {rel}'s SHA-256 isn't the one pins.sh"
                    " pins (docs/practices/dependencies.md)"
                )
            if not git_tracked(rel) or (ROOT / rel).is_symlink():
                err(
                    f"android wrapper: {rel} must be a committed regular file"
                    " (docs/practices/dependencies.md)"
                )
        props_path = ROOT / wrapper / "gradle-wrapper.properties"
        urls = []
        if props_path.is_file():
            for line in props_path.read_text(
                encoding="utf-8", errors="replace"
            ).splitlines():
                if line.startswith("distributionUrl="):
                    urls.append(
                        line[len("distributionUrl=") :].replace("\\:", ":")
                    )
        if len(urls) != 1 or not re.match(
            r"^https://downloads\.gradle\.org/distributions/gradle-[0-9]+\.[0-9]+\.[0-9]+-bin\.zip$",
            urls[0],
        ):
            err(
                "android wrapper: distributionUrl must pin an exact Gradle"
                " release on downloads.gradle.org"
                " (docs/practices/dependencies.md)"
            )
        if not os.access(ROOT / "android/gradlew", os.X_OK):
            err("android wrapper: android/gradlew must be executable")
        jars_proc = run_git("ls-files", "--", "*gradle-wrapper.jar")
        for jar in jars_proc.stdout.decode(
            "utf-8", errors="replace"
        ).splitlines():
            if jar and jar != f"{wrapper}/gradle-wrapper.jar":
                err(
                    f"android wrapper: a wrapper jar other than the pinned one: {jar}"
                    " (docs/practices/dependencies.md)"
                )

    # --- Toolchains for a machine with none ----------------------------------
    toolchain_pins = None
    if (ROOT / "scripts/toolchain/pins.py").is_file():
        toolchain_pins, load_error = load_toolchain_pins()
        if load_error is not None:
            err(
                "toolchain pins.py: cannot load the pinned SDK versions"
                " (docs/practices/dependencies.md)"
            )
        else:
            archives = tuple(getattr(toolchain_pins, "ARCHIVES", ()))
            unpacked = tuple(getattr(toolchain_pins, "UNPACKED", ()))
            raw_files = tuple(getattr(toolchain_pins, "RAW_FILES", ()))
            sdk = tuple(getattr(toolchain_pins, "SDK", ()))
            emulator = tuple(getattr(toolchain_pins, "EMULATOR", ()))
            crates = dict(getattr(toolchain_pins, "CRATES", {}))
            archive_pins = dict(getattr(toolchain_pins, "ARCHIVE_PINS", {}))

            if not archives:
                err(
                    "toolchain pins.py: ARCHIVES is empty"
                    " (docs/practices/dependencies.md)"
                )
            archive_set = set(archives)
            for name in sorted(set(archive_pins) - archive_set):
                err(
                    f"toolchain pins.py: {name} is in ARCHIVE_PINS but not"
                    " ARCHIVES (docs/practices/dependencies.md)"
                )
            for name in archives:
                rec = archive_pins.get(name, {})
                sha = rec.get("sha256")
                if not isinstance(sha, str) or not re.match(
                    r"^[0-9a-f]{64}$", sha
                ):
                    err(
                        f"toolchain pins.py: SHA-256 for {name} is not 64 hex"
                        " chars (docs/practices/dependencies.md)"
                    )
                url = rec.get("url")
                if not isinstance(url, str) or not url.startswith("https://"):
                    err(
                        f"toolchain pins.py: URL for {name} must be https://"
                        " (docs/practices/dependencies.md)"
                    )
                if not nonempty_str(rec, "file"):
                    err(
                        f"toolchain pins.py: no file name pinned for {name}"
                        " (docs/practices/dependencies.md)"
                    )
                if not nonempty_str(rec, "version"):
                    err(
                        f"toolchain pins.py: no version pinned for {name}"
                        " (docs/practices/dependencies.md)"
                    )
            for name in unpacked:
                if name not in archive_set:
                    err(
                        f"toolchain pins.py: {name} is installed but has no"
                        " archive pin (docs/practices/dependencies.md)"
                    )
                rec = archive_pins.get(name, {})
                if not nonempty_str(rec, "top"):
                    err(
                        f"toolchain pins.py: no top-level directory pinned for"
                        f" {name} (docs/practices/dependencies.md)"
                    )
                if not valid_rel_install_path(rec.get("path", "")):
                    err(
                        f"toolchain pins.py: no install path inside the root"
                        f" pinned for {name} (docs/practices/dependencies.md)"
                    )
            unpacked_set = set(unpacked)
            for name in raw_files:
                if name not in archive_set:
                    err(
                        f"toolchain pins.py: {name} is installed but has no"
                        " archive pin (docs/practices/dependencies.md)"
                    )
                if name in unpacked_set:
                    err(
                        f"toolchain pins.py: {name} cannot be in both UNPACKED"
                        " and RAW_FILES (docs/practices/dependencies.md)"
                    )
                rec = archive_pins.get(name, {})
                if not valid_rel_install_path(
                    rec.get("path", ""), require_subdir=True
                ):
                    err(
                        f"toolchain pins.py: no install path inside the root"
                        f" pinned for {name} (docs/practices/dependencies.md)"
                    )
            for name in sdk + emulator:
                if name not in unpacked_set:
                    err(
                        f"toolchain pins.py: {name} is installed but has no"
                        " archive pin (docs/practices/dependencies.md)"
                    )
                    continue
                template = ROOT / f"scripts/toolchain/sdk/{name}.xml"
                if not template.is_file():
                    err(
                        f"toolchain pins.py: no package.xml template for {name}"
                        f" (scripts/toolchain/sdk/{name}.xml)"
                    )
                    continue
                xml_text = template.read_text(
                    encoding="utf-8", errors="replace"
                )
                path_match = re.search(
                    r'<localPackage path="([^"]*)"', xml_text
                )
                listed = (
                    path_match.group(1).replace(";", "/") if path_match else ""
                )
                rev_match = re.search(
                    r"<revision>(.*?)</revision>", xml_text, re.DOTALL
                )
                revision = (
                    ".".join(re.findall(r"[0-9]+", rev_match.group(1)))
                    if rev_match
                    else ""
                )
                rec = archive_pins.get(name, {})
                if f"android-sdk/{listed}" != str(
                    rec.get("path", "")
                ) or revision != str(rec.get("version", "")):
                    err(
                        f"toolchain pins.py: scripts/toolchain/sdk/{name}.xml"
                        f" is {listed} at {revision}, not its pin"
                        " (docs/practices/dependencies.md)"
                    )
            for crate, ver in crates.items():
                if not re.match(r"^[0-9]+\.[0-9]+\.[0-9]+$", str(ver)):
                    err(
                        f"toolchain pins.py: {crate} needs an exact X.Y.Z"
                        " version (docs/practices/dependencies.md)"
                    )

    # --- Android / Gradle ----------------------------------------------------
    if (ROOT / "android").is_dir():
        if not (ROOT / "scripts/android/pins.sh").is_file():
            err(
                "android/ exists but scripts/android/pins.sh is missing"
                " (docs/practices/dependencies.md: pin the Gradle wrapper)"
            )

        for proj in ("app", "ffi", "termlib", "build-logic"):
            if (ROOT / "android" / proj).is_dir():
                lockfile = f"android/{proj}/gradle.lockfile"
                if not (ROOT / lockfile).is_file():
                    err(
                        f"{lockfile} is missing"
                        " (docs/practices/dependencies.md: dependency locking)"
                    )
                elif not git_tracked(lockfile):
                    err(
                        f"{lockfile} is not committed"
                        " (docs/practices/dependencies.md)"
                    )

        root_build = ROOT / "android/build.gradle.kts"
        if (
            not root_build.is_file()
            or "lockAllConfigurations"
            not in root_build.read_text(encoding="utf-8", errors="replace")
        ):
            err(
                "android/build.gradle.kts must enable"
                " dependencyLocking/lockAllConfigurations"
                " (docs/practices/dependencies.md)"
            )
        if (ROOT / "android/build-logic").is_dir():
            bl_build = ROOT / "android/build-logic/build.gradle.kts"
            if (
                not bl_build.is_file()
                or "lockAllConfigurations"
                not in bl_build.read_text(encoding="utf-8", errors="replace")
            ):
                err(
                    "android/build-logic/build.gradle.kts must enable"
                    " dependencyLocking/lockAllConfigurations"
                    " (docs/practices/dependencies.md)"
                )

        vm = "android/gradle/verification-metadata.xml"
        vm_path = ROOT / vm
        if not vm_path.is_file():
            err(
                f"{vm} is missing"
                " (docs/practices/dependencies.md: dependency verification)"
            )
        else:
            vm_text = vm_path.read_text(encoding="utf-8", errors="replace")
            if "<verify-metadata>true</verify-metadata>" not in vm_text:
                err(
                    f"{vm} must set <verify-metadata>true</verify-metadata>"
                    " (docs/practices/dependencies.md)"
                )
            if not re.search(r'<sha256\s+value="[0-9a-f]{64}"', vm_text):
                err(
                    f"{vm} contains no sha256 pins"
                    " (docs/practices/dependencies.md)"
                )
            if not git_tracked(vm):
                err(f"{vm} is not committed (docs/practices/dependencies.md)")

        gradle_files = []
        for cfg in (
            "settings.gradle.kts",
            "build.gradle.kts",
            "gradle.properties",
        ):
            if (ROOT / cfg).is_file():
                gradle_files.append(Path(cfg))
        for dirpath, dirnames, filenames in os.walk(ROOT / "android"):
            dirnames[:] = sorted(
                d for d in dirnames if d not in ("build", ".gradle")
            )
            rel_dir = Path(dirpath).relative_to(ROOT)
            for name in sorted(filenames):
                if name.endswith(".gradle.kts") or name == "gradle.properties":
                    gradle_files.append(rel_dir / name)

        if gradle_files:
            bad_http = find_bad_lines(gradle_files, r"http://", lambda _l: True)
            if bad_http:
                err(
                    "http:// URLs are forbidden in Gradle config"
                    " (docs/practices/dependencies.md):\n" + "\n".join(bad_http)
                )
            bad_dyn = find_bad_lines(
                gradle_files,
                r'"[^"]*:[^"]*:(?:latest\.[a-z]+|[0-9.]*\+)"',
                lambda _l: True,
            )
            if bad_dyn:
                err(
                    "dynamic Gradle dependency versions are forbidden"
                    " (docs/practices/dependencies.md):\n" + "\n".join(bad_dyn)
                )
            bad_repo = find_bad_lines(
                gradle_files,
                r"gradlePluginPortal\(|mavenLocal\(|jcenter\(|(?:maven|ivy|flatDir)\s*[({]",
                lambda _l: True,
            )
            if bad_repo:
                err(
                    "Gradle repositories other than google() and"
                    " mavenCentral() are forbidden"
                    " (docs/practices/dependencies.md):\n" + "\n".join(bad_repo)
                )

        for settings in (
            "settings.gradle.kts",
            "android/settings.gradle.kts",
            "android/build-logic/settings.gradle.kts",
        ):
            spath = ROOT / settings
            if spath.is_file() and (
                "RepositoriesMode.FAIL_ON_PROJECT_REPOS"
                not in spath.read_text(encoding="utf-8", errors="replace")
            ):
                err(
                    f"{settings} must set repositoriesMode to"
                    " FAIL_ON_PROJECT_REPOS (docs/practices/dependencies.md)"
                )

        # Match Gradle's SDK tools and platform to the provisioner's install paths.
        catalog = "android/gradle/libs.versions.toml"
        if toolchain_pins is not None:
            sdk_set = set(getattr(toolchain_pins, "SDK", ()))
            archive_pins = dict(getattr(toolchain_pins, "ARCHIVE_PINS", {}))
            tools = read_catalog_version("android-build-tools")
            compile_sdk = read_catalog_version("android-compile-sdk")
            compile_minor = read_catalog_version("android-compile-sdk-minor")
            platform_ver = (
                f"{compile_sdk}.{compile_minor}"
                if compile_sdk and compile_minor
                else None
            )
            if (
                not tools
                or "build-tools" not in sdk_set
                or archive_pins.get("build-tools", {}).get("path")
                != f"android-sdk/build-tools/{tools}"
            ):
                err(
                    f"{catalog} must pin android-build-tools at the"
                    " provisioned SDK build tools"
                )
            if (
                not platform_ver
                or "platform" not in sdk_set
                or archive_pins.get("platform", {}).get("path")
                != f"android-sdk/platforms/android-{platform_ver}"
            ):
                err(
                    f"{catalog} must pin android-compile-sdk and"
                    " android-compile-sdk-minor at the provisioned SDK platform"
                )

        if (ROOT / "android/termlib").is_dir() or (
            ROOT / "android/ffi"
        ).is_dir():
            if not git_tracked(catalog):
                err(f"{catalog} must be committed")
            for package in ("ndk", "cmake"):
                cat_ver = read_catalog_version(f"android-{package}") or ""
                inst_ver = ""
                if toolchain_pins is not None and package in set(
                    getattr(toolchain_pins, "SDK", ())
                ):
                    inst_ver = str(
                        dict(getattr(toolchain_pins, "ARCHIVE_PINS", {}))
                        .get(package, {})
                        .get("version", "")
                    )
                if not re.match(r"^[0-9]+\.[0-9]+\.[0-9]+$", cat_ver) or (
                    inst_ver and cat_ver != inst_ver
                ):
                    err(
                        f"{catalog} must pin android-{package} exactly at its"
                        " SDK toolchain version"
                    )

        if (ROOT / "android/termlib").is_dir():
            termlib_build = ROOT / "android/termlib/build.gradle.kts"
            tb_text = (
                termlib_build.read_text(encoding="utf-8", errors="replace")
                if termlib_build.is_file()
                else ""
            )
            if not re.search(
                r"^\s*ndkVersion\s*=\s*libs\.versions\.android\.ndk\.get\(\)\s*$",
                tb_text,
                re.MULTILINE,
            ):
                err(
                    "android/termlib/build.gradle.kts must pin ndkVersion"
                    " exactly through the Gradle catalog"
                )
            if not re.search(
                r"^\s*version\s*=\s*libs\.versions\.android\.cmake\.get\(\)\s*$",
                tb_text,
                re.MULTILINE,
            ):
                err(
                    "android/termlib/build.gradle.kts must pin CMake exactly"
                    " through the Gradle catalog"
                )

        if (ROOT / "android/ffi").is_dir():
            ffi_build = ROOT / "android/ffi/build.gradle.kts"
            fb_text = (
                ffi_build.read_text(encoding="utf-8", errors="replace")
                if ffi_build.is_file()
                else ""
            )
            if not re.search(
                r"^\s*ndkVersion\s*=\s*libs\.versions\.android\.ndk\.get\(\)\s*$",
                fb_text,
                re.MULTILINE,
            ):
                err(
                    "android/ffi/build.gradle.kts must pin ndkVersion exactly"
                    " through the Gradle catalog"
                )
            rust_lib = "android/ffi/rust-library.properties"
            rust_lib_path = ROOT / rust_lib
            cargo_ndk_vals = []
            if rust_lib_path.is_file():
                for line in rust_lib_path.read_text(
                    encoding="utf-8", errors="replace"
                ).splitlines():
                    if line.startswith("cargoNdk="):
                        cargo_ndk_vals.append(line[len("cargoNdk=") :])
            cargo_ndk = (
                cargo_ndk_vals[0]
                if len(cargo_ndk_vals) == 1
                else "\n".join(cargo_ndk_vals)
            )
            pinned_ndk = ""
            if toolchain_pins is not None:
                pinned_ndk = str(
                    dict(getattr(toolchain_pins, "CRATES", {})).get(
                        "cargo-ndk", ""
                    )
                )
            if not re.match(r"^[0-9]+\.[0-9]+\.[0-9]+$", cargo_ndk) or (
                pinned_ndk and cargo_ndk != pinned_ndk
            ):
                at = (
                    f" at {pinned_ndk}, the version scripts/toolchain/pins.py pins,"
                    if pinned_ndk
                    else ""
                )
                err(
                    f"{rust_lib} must require cargo-ndk exactly{at}"
                    f" (docs/practices/dependencies.md), got:"
                    f" {cargo_ndk or '<none>'}"
                )

    wrapper_props = find_named(
        r"^gradle-wrapper\.properties$", {"third_party", ".git", ".ci"}
    )
    for wp in wrapper_props:
        text = (ROOT / wp).read_text(encoding="utf-8", errors="replace")
        if not re.search(
            r"^distributionSha256Sum=[0-9a-f]{64}$", text, re.MULTILINE
        ):
            err(
                f"{wp} lacks a distributionSha256Sum pin"
                " (docs/practices/dependencies.md)"
            )

    # --- energy: no new wakeups ----------------------------------------------
    wake_proc = run_git(
        "ls-files",
        ":(glob)android/**/src/main/**",
        "android/termlib/patches/*",
        "crates/*/src/*",
    )
    wake_files = [
        Path(p)
        for p in wake_proc.stdout.decode("utf-8", errors="replace").splitlines()
        if p and (ROOT / p).is_file()
    ]
    if wake_files:
        bad_wake = find_bad_lines(
            wake_files,
            r"\b(?:AlarmManager|AlarmManagerCompat|WorkManager|JobScheduler"
            r"|JobService|newWakeLock|WakeLock|java\.util\.Timer"
            r"|ScheduledExecutorService|ScheduledThreadPoolExecutor"
            r"|newScheduledThreadPool|CountDownTimer|fixedRateTimer"
            r"|postDelayed|postAtTime|sendMessageDelayed"
            r"|postFrameCallbackDelayed)\b",
            lambda _l: True,
        )
        if bad_wake:
            err(
                'wakeup/scheduling APIs are forbidden (docs/energy.md, "Constraints"):\n'
                + "\n".join(bad_wake)
            )

    # --- macOS energy: no idle display links or power assertions -------------
    mac_wake_proc = run_git("ls-files", ":(glob)macos/Sources/**/*.swift")
    mac_wake_files = [
        Path(p)
        for p in mac_wake_proc.stdout.decode(
            "utf-8", errors="replace"
        ).splitlines()
        if p and (ROOT / p).is_file()
    ]
    if mac_wake_files:
        bad_mac_wake = find_bad_lines(
            mac_wake_files,
            r"\b(?:CVDisplayLink|CADisplayLink|IOPMAssertionCreate\w*)\b",
            lambda _l: True,
        )
        if bad_mac_wake:
            err(
                "macOS wakeup/display-link APIs are forbidden (docs/macos/design.md):\n"
                + "\n".join(bad_mac_wake)
            )

    # --- SwiftPM lockfile pins (when any external Swift packages exist) ------
    pkg_swift = ROOT / "macos/Package.swift"
    pkg_resolved = ROOT / "macos/Package.resolved"
    if pkg_swift.is_file():
        swift_text = pkg_swift.read_text("utf-8", errors="replace")
        has_remote_pkg = bool(
            re.search(r"\.package\s*\([^)]*\burl\s*:", swift_text, re.S)
        )
        if has_remote_pkg and not pkg_resolved.is_file():
            err(
                "macos/Package.swift declares a remote package without a"
                " committed macos/Package.resolved"
            )
    if pkg_resolved.is_file():
        import json as _json

        if not git_tracked("macos/Package.resolved"):
            err(
                "macos/Package.resolved exists but is not tracked in git"
                " (docs/practices/dependencies.md)"
            )
        try:
            resolved_data = _json.loads(pkg_resolved.read_text("utf-8"))
        except (OSError, ValueError) as exc:
            err(f"macos/Package.resolved is not valid JSON: {exc}")
        else:
            if not isinstance(resolved_data, dict):
                err("macos/Package.resolved must be a JSON object")
            elif resolved_data.get("version") not in (2, 3) or not isinstance(
                resolved_data.get("pins"), list
            ):
                err(
                    "macos/Package.resolved must use schema version 2 or 3"
                    " with a pins array"
                )
            else:
                for pin in resolved_data["pins"]:
                    if not isinstance(pin, dict):
                        err(
                            "macos/Package.resolved: pin entry must be an object"
                        )
                        continue
                    identity = pin.get("identity", "unknown")
                    location = pin.get("location", "")
                    if (
                        isinstance(location, str)
                        and location
                        and not location.startswith("https://")
                    ):
                        err(
                            "macos/Package.resolved: pin location must use"
                            f" https:// ({identity})"
                        )
                    state = pin.get("state")
                    if not isinstance(state, dict):
                        err(
                            "macos/Package.resolved: pin state must be an"
                            f" object ({identity})"
                        )
                        continue
                    rev = state.get("revision", "")
                    if not isinstance(rev, str) or not re.fullmatch(
                        r"[0-9a-f]{40}", rev
                    ):
                        err(
                            "macos/Package.resolved: every pin must lock a"
                            f" 40-char revision ({identity})"
                        )
                    if state.get("branch"):
                        err(
                            "macos/Package.resolved: branch pins are forbidden"
                            f" ({identity})"
                        )

    energy_proc = run_git(
        "ls-files",
        ":(glob)android/**/src/main/**/diagnostics/**",
        "crates/tntmux-core/src/energy.rs",
    )
    energy_files = [
        Path(p)
        for p in energy_proc.stdout.decode(
            "utf-8", errors="replace"
        ).splitlines()
        if p and (ROOT / p).is_file()
    ]
    if energy_files:
        bad_energy = find_bad_lines(
            energy_files,
            r"(?:^|[^A-Za-z0-9_])(?:delay|launch|sleep|sleep_until|interval"
            r"|spawn|schedule|thread|Thread)\s*[({]"
            r"|(?:^|[^A-Za-z0-9_])(?:Handler|Timer)(?:[^A-Za-z0-9_]|$)",
            lambda _l: True,
        )
        if bad_energy:
            err(
                'the energy recorder must not schedule work (docs/energy.md, "Constraints"):\n'
                + "\n".join(bad_energy)
            )

    # --- Gboard trace logging ------------------------------------------------
    trace_proc = run_git(
        "grep",
        "-l",
        "-e",
        "TntmuxTrace",
        "-e",
        "traceIme",
        "--",
        "android",
        ":!*.json",
    )
    trace_logging = trace_proc.stdout.decode("utf-8", errors="replace").strip()
    if trace_logging:
        err(
            "the Gboard trace build's logging is in the tree"
            f" (restore it from git):\n{trace_logging}"
        )

    # --- downloads run unverified --------------------------------------------
    any_dir = r"(/[^[:space:]|;&]*/)?"
    reader = (
        any_dir
        + r"((sudo|env)\b[^|;&#]*[[:space:]]"
        + any_dir
        + r")?((ba|z|da|k)?sh\b|(python3?|perl|ruby|node)[[:space:]]+-([[:space:]]|$))"
    )
    global_flag = r"[[:space:]](-g|--global|--location[= ]global)\b"
    not_ours = [
        ":!*.md",
        ":(exclude,glob)**/scripts/check-repo-policy.py",
        ":(exclude,glob)**/scripts/test-repo-policy.py",
    ]
    grep1 = run_git(
        "grep",
        "-nE",
        "-e",
        r"(curl|wget)\b[^#]*[^|]\|[[:space:]]*" + reader,
        "-e",
        r"""(^|[[:space:];&|(/])((ba|z|da|k)?sh([[:space:]]+-[^[:space:]]+)*[[:space:]]+(<[[:space:]]*)?|source[[:space:]]+|\.[[:space:]]+|eval[[:space:]]+)["']?(\$\(|<\()[[:space:]]*(curl|wget)\b""",
        "-e",
        r"\b(npm|pnpm)\b[^#]*[[:space:]](install|i|add|update|up)\b[^#]*"
        + global_flag,
        "-e",
        r"\b(npm|pnpm)\b[^#]*"
        + global_flag
        + r"[^#]*[[:space:]](install|i|add|update|up)\b",
        "-e",
        r"\byarn[[:space:]]+global[[:space:]]+add\b",
        "-e",
        r"(^|[[:space:];&|(])(npx|npm[[:space:]]+exec|pnpm[[:space:]]+dlx)[[:space:]]",
        "--",
        *not_ours,
    )
    grep2 = run_git(
        "grep",
        "-nE",
        "-e",
        r"^[[:space:]]*\|[[:space:]]*" + reader,
        "--",
        "*.sh",
        "*.bash",
        "*Dockerfile*",
        "*.yml",
        "*.yaml",
        *not_ours,
    )
    comment_re = re.compile(r"^[^:]+:[0-9]+:\s*(?:#|//)")
    unpinned_installs = [
        line
        for proc in (grep1, grep2)
        for line in proc.stdout.decode("utf-8", errors="replace").splitlines()
        if line and not comment_re.match(line)
    ]
    if unpinned_installs:
        err(
            "a download run unverified, or a global package install, is forbidden. Download"
            " to a file and check its SHA-256 before running it, as"
            " scripts/toolchain/install.py does, and install packages from a"
            " lockfile (docs/practices/dependencies.md):\n"
            + "\n".join(unpinned_installs)
        )

    # --- file names and doc length -------------------------------------------
    ls_non_tp = run_git("ls-files", "--", ":!third_party/**")
    code_re = re.compile(
        r"(?:^|[^A-Za-z0-9])(?:Sys|App|Core|FFI|Term|Ext|Build|Doc)-[0-9]+(?:[^A-Za-z0-9]|$)"
    )
    coded = [
        line
        for line in ls_non_tp.stdout.decode(
            "utf-8", errors="replace"
        ).splitlines()
        if code_re.search(line)
    ]
    if coded:
        err(
            "a file's name carries a planning code; name the file for what it"
            " holds:\n" + "\n".join(coded)
        )

    doc_base = (
        os.environ.get("TNTMUX_PACKAGE_BASE_REF")
        or os.environ.get("TNTMUX_CI_BASE")
        or "origin/main"
    )
    if doc_base == ZERO_SHA:
        doc_base = "HEAD"
    long_hits = long_docs(exported_docs(), doc_base)
    if long_hits:
        err(
            f"a doc over {DOC_BUDGET} lines may only shrink: split it by topic,"
            " or cut what another doc already says:\n" + "\n".join(long_hits)
        )

    # --- result ---
    if (
        (ROOT / "android/app/build.gradle.kts").is_file()
        or (ROOT / "scripts/ci/coverage_gate.py").is_file()
        or (
            ROOT
            / "android/build-logic/src/main/java/com/tntmux/buildlogic/CoveragePlugin.java"
        ).is_file()
    ):
        if not (ROOT / "scripts/ci/policy.py").is_file():
            err("Android build requires scripts/ci/policy.py (fail closed)")
        elif not run_python_check("scripts/ci/policy.py"):
            err("Gradle pins or test runtime isolation failed")

    if viol == 0:
        print(f"{PROG}: repo policy OK")
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
