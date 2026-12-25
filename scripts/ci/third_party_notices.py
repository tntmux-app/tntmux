#!/usr/bin/env python3
"""THIRD_PARTY_NOTICES: the notices for the third-party software the app ships (docs/dependency-vetting.md,
"Third-party notices").

  third_party_notices.py          after a change to anything it's made from: writes it afresh
  third_party_notices.py --check  offline: whether it's current (test_third_party_notices runs it)

It's made from:
- the crates of the app's Rust library: those it links, and the macros that generate code in it. cargo-about
  (CARGO_ABOUT) reads their license files, and picks from an OR by deny.toml's allowlist, Apache-2.0 first. Its
  list must be cargo tree's normal dependencies for the ABIs the app's build builds it for (FFI_INPUTS);
- the artifacts the app ships (dependency_audit's), with the licenses docs/dependency-audit.csv records, which must
  be current, and any NOTICE file inside them;
- termlib at its pinned commit, and the patches that change it;
- the packages' own files where their metadata gives no notice: the C code they bundle (AWS-LC, libffi, libvterm),
  and a crate whose license text cargo-about could only give as a template.

It fails until someone reviews a crate or an artifact that brings native code (NATIVE, ANDROID_NATIVE), a license
text with no copyright holder (CRATE_FILES), or an artifact that isn't Apache-2.0.

Its fingerprint line is a SHA-256 of what it's made from and of the file itself, which --check recomputes
offline. A change to any input, or an edit by hand, fails until the file is generated again."""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import tomllib
import xml.etree.ElementTree as ET
import zipfile

import dependency_audit as audit
import patch_series
import source_patches

ROOT = audit.ROOT
NOTICES = "THIRD_PARTY_NOTICES"
HINT = "run python3 scripts/ci/third_party_notices.py"
CARGO_ABOUT = "0.9.3"
INSTALL = f"cargo install --locked --features cli cargo-about@{CARGO_ABOUT}"
FFI = "tntmux-ffi"
# What the app's build (`android/build-logic`) builds the library from: its ABIs, and Cargo's arguments after
# `cargo ndk -t <ABI>… -o <dir>`.
FFI_INPUTS = "android/ffi/rust-library.properties"
CARGO_CONFIG = ".cargo/config.toml"
# The library's build, as the app's build runs it: the crate cargo-about and cargo tree are asked about, with its
# default features. Other arguments fail until the notices model them.
BUILD = f"build -p {FFI} --release --locked"
# cargo-ndk's ABIs, as Rust targets.
TARGETS = {
    "arm64-v8a": "aarch64-linux-android",
    "armeabi-v7a": "armv7-linux-androideabi",
    "x86": "i686-linux-android",
    "x86_64": "x86_64-linux-android",
}
PATCHES = "android/termlib/patches"
VENDOR = "third_party/termlib.metadata.json"
LIBVTERM = "lib/src/main/cpp/libvterm/LICENSE"
# The SHA-256 of apache.org's LICENSE-2.0.txt, which termlib's LICENSE is. The artifacts are listed under it too.
APACHE = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
# The MIT text and copyright in the bundled libvterm LICENSE. Review changes at a pin update.
LIBVTERM_MIT = (
    "66c627cf44f0c59daf81ba442e62e9b3d3cd1091a41e116de5ea9058a57bbba7"
)
JNA = "net.java.dev.jna:jna"
# libffi, in JNA's native library: its LICENSE at the JNA release the app ships, copied by hand. A JNA upgrade
# fails until it's checked again.
LIBFFI = {
    "file": "docs/notices/libffi-LICENSE",
    "jna": "5.19.1",
    "source": "https://github.com/java-native-access/jna/blob/5.19.1/native/libffi/LICENSE",
}
# Crate files given whole in part 4: what each covers, and the file.
CRATE_FILES = {
    "aws-lc-sys": ("AWS-LC, the C code it bundles and builds", "LICENSE"),
    # cargo-about reads its combined Apache-2.0 and ISC file as neither, so it has only ISC's template.
    "aws-lc-rs": ("its ISC license, with its copyright", "LICENSE"),
}
# Shipped crates that build native code (NATIVE_BUILDS among their build dependencies, or a `links` key), as
# reviewed: where the notices of what they build are.
NATIVE = {
    "aws-lc-sys": "its LICENSE, in part 4",
    "aws-lc-rs": "none: it only links aws-lc-sys's library",
}
NATIVE_BUILDS = {"cc", "cmake", "pkg-config", "bindgen"}
# Shipped artifacts' native libraries, as reviewed: each artifact's libraries, and where their code's notices are.
# Another library, or another artifact's, fails until it's reviewed.
ANDROID_NATIVE = {
    JNA: (
        {"libjnidispatch.so"},
        "libffi's, in part 4 (LIBFFI); JNA's own code is its Apache-2.0",
    ),
    "androidx.graphics:graphics-path": (
        {"libandroidx.graphics.path.so"},
        "none: the Android Open Source Project's own Apache-2.0 code",
    ),
    "androidx.datastore:datastore-core-android": (
        {"libdatastore_shared_counter.so"},
        "none: the Android Open Source Project's own Apache-2.0 code",
    ),
}
NOTICE_FILE = re.compile(r"(?:^|/)NOTICE(?:\.txt|\.md)?$", re.IGNORECASE)
# The SPDX template's placeholders, which cargo-about's own copy of a license has where a crate's file wasn't read.
TEMPLATE = re.compile(
    r"<\s*(?:year|owner|copyright holders?)\s*>", re.IGNORECASE
)
FINGERPRINT = re.compile(r"^Fingerprint: ([0-9a-f]{64})$", re.MULTILINE)
SOURCE = "https://github.com/tntmux-app/tntmux"


class NoticesError(Exception):
    pass


def sha256(data):
    return hashlib.sha256(
        data if isinstance(data, bytes) else data.encode()
    ).hexdigest()


def run(root, *args):
    result = subprocess.run(args, cwd=root, capture_output=True, text=True)
    if result.returncode:
        raise NoticesError(
            f"{' '.join(args)}: {result.stderr.strip()[-2000:] or f'exit {result.returncode}'}"
        )
    return result.stdout


# --- what it's made from -------------------------------------------------------------------------------------


def library_settings(root):
    """FFI_INPUTS' settings: key=value lines, as Java's Properties reads them, between # comments."""
    settings = {}
    for line in (root / FFI_INPUTS).read_text().splitlines():
        line = line.strip()
        if line and not line.startswith(("#", "!")):
            key, _, value = line.partition("=")
            settings[key.strip()] = value.strip()
    return settings


def abis(root):
    """The ABIs the app's build builds the library for (FFI_INPUTS), whose build must be BUILD."""
    settings = library_settings(root)
    build = " ".join(settings.get("build", "").split())
    if build != BUILD:
        raise NoticesError(
            f"{FFI_INPUTS} runs cargo ndk's {build!r}, and the notices model "
            f"{BUILD!r}: make them model it (third_party_notices.BUILD)"
        )
    names = settings.get("abis", "").split()
    if not names:
        raise NoticesError(f"{FFI_INPUTS} names no ABIs")
    for name in names:
        if name not in TARGETS:
            raise NoticesError(
                f"{FFI_INPUTS} builds for {name}, which third_party_notices.TARGETS doesn't name"
            )
    return sorted(names)


def manifests(root):
    """The root Cargo.toml and each workspace member's."""
    members = tomllib.loads((root / "Cargo.toml").read_text())["workspace"][
        "members"
    ]
    return [
        "Cargo.toml",
        *(f"{member}/Cargo.toml" for member in sorted(members)),
    ]


def audit_rows(root, ecosystem):
    fields, rows = audit.read(root)
    if fields != audit.COLUMNS:
        raise NoticesError(
            f"{audit.AUDIT} is missing or has other columns: {audit.HINT}"
        )
    return [row for row in rows if row["ecosystem"] == ecosystem]


def patch_files(root):
    """termlib's patch files: `series` and the patches."""
    directory = root / PATCHES
    return [directory / "series", *sorted(directory.glob("*.patch"))]


def archives(root):
    """[(package, version, file, SHA-256)] of every AAR and JAR the build pins for an artifact the app ships."""
    pins = audit.verification(root)
    found = []
    for package, version in sorted(audit.artifacts(root)):
        group, _, name = package.partition(":")
        for file, pinned in sorted(pins[group, name, version].items()):
            if file.endswith((".aar", ".jar")) and not file.endswith(
                ("-sources.jar", "-javadoc.jar")
            ):
                if pinned is None:
                    raise NoticesError(
                        f"{audit.VERIFICATION} pins no SHA-256 for {package} {version}'s {file}"
                    )
                found.append((package, version, file, pinned))
    return found


def made_from(root):
    """What the file is made from, as one string: input files' SHA-256 hashes, and what it reads from others."""
    files = [
        *manifests(root),
        "Cargo.lock",
        "deny.toml",
        "rust-toolchain.toml",
        LIBFFI["file"],
        VENDOR,
    ]
    files += [CARGO_CONFIG] if (root / CARGO_CONFIG).exists() else []
    record = {path: sha256((root / path).read_bytes()) for path in files}
    record["generator"] = sha256(Path(__file__).read_bytes())
    record["source-patches"] = source_patches.inputs(root)
    # What it uses of the audit's script: which artifacts ship, and how their licenses read.
    record["audit"] = sha256(
        json.dumps(
            [sorted(audit.SHIPPED), audit.LICENSE_NAMES, audit.CHOICES],
            sort_keys=True,
        )
    )
    record["abis"] = abis(root)
    record["artifacts"] = sorted(
        f"{package}:{version}={sha}"
        for (package, version), sha in audit.artifacts(root).items()
    )
    record["archives"] = [
        f"{package}:{version}/{file}={sha}"
        for package, version, file, sha in archives(root)
    ]
    record["licenses"] = sorted(
        f"{row['ecosystem']} {row['package']} {row['version']}: {row['license_metadata']}"
        for ecosystem in ("maven", "git")
        for row in audit_rows(root, ecosystem)
    )
    record["termlib"] = audit.termlib(root)[1]
    record["patches"] = {
        path.name: sha256(path.read_bytes()) for path in patch_files(root)
    }
    return json.dumps(record, sort_keys=True)


def fingerprint(record, text):
    return sha256(
        record
        + "\n"
        + FINGERPRINT.sub("Fingerprint: " + "0" * 64, text, count=1)
    )


# --- the check -----------------------------------------------------------------------------------------------


def check(root=ROOT):
    """What's wrong with THIRD_PARTY_NOTICES: nothing, unless an input changed or the file was edited by hand."""
    path = root / NOTICES
    if not path.exists():
        return [f"{NOTICES} is missing: {HINT}"]
    text = path.read_text()
    match = FINGERPRINT.search(text)
    if match is None:
        return [f"{NOTICES} has no fingerprint line: {HINT}"]
    try:
        record = made_from(root)
    except (
        NoticesError,
        audit.AuditError,
        source_patches.PatchError,
        OSError,
        KeyError,
        json.JSONDecodeError,
        tomllib.TOMLDecodeError,
        ET.ParseError,
    ) as error:
        return [f"{error}: fix it, then {HINT}"]
    if match.group(1) != fingerprint(record, text):
        return [
            f"{NOTICES} is out of date, or was edited by hand: {HINT}, which needs cargo-about {CARGO_ABOUT} "
            f"({INSTALL})"
        ]
    return []


# --- the Rust library ----------------------------------------------------------------------------------------


def about_config(root, targets):
    """cargo-about's configuration: deny.toml's licenses with Apache-2.0 first, so an OR picks it, and its
    exceptions per crate; the library's targets, but not its build dependencies or dev ones."""
    licenses = tomllib.loads((root / "deny.toml").read_text())["licenses"]
    accepted = sorted(licenses["allow"], key=lambda name: name != "Apache-2.0")
    lines = [
        f"accepted = {json.dumps(accepted)}",
        f"targets = {json.dumps(targets)}",
        "ignore-build-dependencies = true",
        "ignore-dev-dependencies = true",
        "",
    ]
    for exception in licenses.get("exceptions", []):
        lines += [
            f"[{json.dumps(exception['name'])}]",
            f"accepted = {json.dumps(exception['allow'])}",
            "",
        ]
    return "\n".join(lines)


def linked(root, targets):
    """{(name, version)} of the crates cargo tree's normal dependencies of the library reach, for any target: those
    linked, and the macros (and what they use) that generate code in it."""
    found = set()
    for target in targets:
        tree = run(
            root,
            "cargo",
            "tree",
            "--locked",
            "--offline",
            "-p",
            FFI,
            "--target",
            target,
            "-e",
            "normal",
            "--prefix",
            "none",
            "-f",
            "{p}",
        )
        for line in tree.splitlines():
            name, version = line.split()[:2]
            found.add((name, version.removeprefix("v")))
    return found


def cargo_about(root, targets):
    """cargo-about's JSON for the library, after checking it's the pinned version."""
    try:
        version = run(root, "cargo", "about", "--version").strip()
    except NoticesError as error:
        raise NoticesError(f"{error}: install it with {INSTALL}") from error
    if version != f"cargo-about {CARGO_ABOUT}":
        raise NoticesError(
            f"{version} isn't cargo-about {CARGO_ABOUT}: {INSTALL}"
        )
    run(root, "cargo", "fetch", "--locked")
    with tempfile.TemporaryDirectory() as scratch:
        config, output = (
            Path(scratch) / "about.toml",
            Path(scratch) / "about.json",
        )
        config.write_text(about_config(root, targets))
        run(
            root,
            "cargo",
            "about",
            "generate",
            "--frozen",
            "--fail",
            "--format",
            "json",
            "-m",
            f"crates/{FFI}/Cargo.toml",
            "-c",
            str(config),
            "-o",
            str(output),
        )
        return json.loads(output.read_text())


def license_text(text):
    """A license's text as the notices give it: Unix line endings, no trailing spaces, and no blank lines around it."""
    lines = [
        line.rstrip()
        for line in text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    ]
    return "\n".join(lines).strip("\n")


def words(text):
    """A text's words: two copies of a license that differ only in spacing or line breaks are given once."""
    return " ".join(text.split())


def rust(root, about):
    """The library's crates, their licenses' texts, and the crate files part 4 gives whole."""
    targets = [TARGETS[abi] for abi in abis(root)]
    packages = {
        (crate["package"]["name"], crate["package"]["version"]): crate
        for crate in about["crates"]
    }
    tree = linked(root, targets)
    if set(packages) != tree:
        extra, missing = set(packages) - tree, tree - set(packages)
        raise NoticesError(
            f"cargo-about's crates aren't cargo tree's: it adds {sorted(extra)} and misses "
            f"{sorted(missing)}"
        )
    workspace = audit.members(root)
    ours = {
        key
        for key, crate in packages.items()
        if crate["package"]["source"] is None and key[0] in workspace
    }
    texts, used = {}, {}
    for license in about["licenses"]:
        users = sorted(
            {
                (user["crate"]["name"], user["crate"]["version"])
                for user in license["used_by"]
            }
            - ours
        )
        for user in users:
            used.setdefault(user, set()).add(license["id"])
        text = license_text(license["text"])
        if TEMPLATE.search(text):
            # A template, with no copyright holder in it: each crate's own file must give the notice instead.
            for name, version in users:
                if name not in CRATE_FILES:
                    raise NoticesError(
                        f"cargo-about has only the template of {license['id']} for {name} {version}, "
                        "with no copyright in it: give its own file in CRATE_FILES"
                    )
            continue
        if users:
            entry = texts.setdefault(
                (license["id"], words(text)),
                {
                    "id": license["id"],
                    "name": license["name"],
                    "text": text,
                    "users": [],
                },
            )
            entry["users"] += [f"{name} {version}" for name, version in users]
    crates, files = [], []
    for key in sorted(packages.keys() - ours):
        package = packages[key]["package"]
        if key not in used:
            raise NoticesError(
                f"cargo-about gave {key[0]} {key[1]} no license text"
            )
        crates.append((*key, packages[key]["license"], sorted(used[key])))
        builds = {
            dependency["name"]
            for dependency in package["dependencies"]
            if dependency.get("kind") == "build"
        }
        if (builds & NATIVE_BUILDS or package.get("links")) and package[
            "name"
        ] not in NATIVE:
            raise NoticesError(
                f"{package['name']} {package['version']} builds native code, which NATIVE doesn't "
                "name: find the notices of the code it builds, and add them"
            )
        directory = Path(package["manifest_path"]).parent
        given = (
            [CRATE_FILES[package["name"]]]
            if package["name"] in CRATE_FILES
            else []
        )
        given += [
            ("its NOTICE file", path.name)
            for path in sorted(directory.iterdir())
            if path.is_file() and NOTICE_FILE.search(path.name)
        ]
        for covers, file in given:
            files.append(
                (
                    *key,
                    covers,
                    file,
                    license_text(
                        (directory / file).read_text(errors="replace")
                    ),
                )
            )
    return crates, texts, files


# --- the Android libraries -----------------------------------------------------------------------------------


def gradle_caches():
    homes = [os.environ.get("GRADLE_USER_HOME"), str(Path.home() / ".gradle")]
    return [Path(home) / "caches/modules-2/files-2.1" for home in homes if home]


def artifact(group, name, version, file, pinned, get=audit.fetch, caches=None):
    """The bytes of an artifact's file with the pinned SHA-256: Gradle's cached copy, or a fetched one. Gradle
    module metadata can name a file other than its URL's name-version.ext, so both are tried."""
    for cache in gradle_caches() if caches is None else caches:
        for path in sorted((cache / group / name / version).glob(f"*/{file}")):
            data = path.read_bytes()
            if sha256(data) == pinned:
                return data
    names = list(dict.fromkeys([file, f"{name}-{version}{Path(file).suffix}"]))
    mismatched = []
    for repository in audit.REPOSITORIES:
        for candidate in names:
            url = f"{repository}/{group.replace('.', '/')}/{name}/{version}/{candidate}"
            try:
                data, _ = get(url)
            except audit.NotFound:
                continue
            if sha256(data) == pinned:
                return data
            mismatched.append(url)
    if mismatched:
        raise NoticesError(
            f"{', '.join(mismatched)} doesn't have the SHA-256 {audit.VERIFICATION} pins for {file}"
        )
    raise NoticesError(
        f"{file} is in neither Gradle's cache nor {' or '.join(audit.REPOSITORIES)}"
    )


def archive_entries(data):
    """[(entry, bytes)] of what the build packages from a JAR or AAR: its files, and those of an AAR's classes.jar
    and libs/*.jar. Another JAR inside (Compose's inspector.jar, which Android Studio reads) isn't packaged."""
    found = []
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for entry in sorted(archive.namelist()):
            content = archive.read(entry)
            if entry == "classes.jar" or (
                entry.startswith("libs/") and entry.endswith(".jar")
            ):
                with zipfile.ZipFile(io.BytesIO(content)) as inner:
                    found += [
                        (f"{entry}!{name}", inner.read(name))
                        for name in sorted(inner.namelist())
                    ]
            elif not entry.endswith(".jar"):
                found.append((entry, content))
    return found


def android(root, get=audit.fetch, caches=None):
    """[(package, version, license note)] of what the app ships, all Apache-2.0, and [(package, version, entry,
    text)] of the NOTICE files inside them. Every AAR and JAR the build pins for an artifact is read."""
    licenses = {
        (row["package"], row["version"]): row["license_metadata"]
        for row in audit_rows(root, "maven")
    }
    listed, notices = [], []
    for package, version in sorted(audit.artifacts(root)):
        terms = [
            audit.LICENSE_NAMES.get(name, name)
            for name in licenses[package, version].split("; ")
        ]
        chosen = audit.CHOICES.get(package) or (
            terms[0] if len(set(terms)) == 1 else None
        )
        if chosen != "Apache-2.0" or chosen not in terms:
            raise NoticesError(
                f"{package} {version} is {' or '.join(terms)}: the notices give only Apache-2.0 "
                "artifacts, so add how they give its license"
            )
        note = (
            ""
            if len(set(terms)) == 1
            else f"{' OR '.join(sorted(set(terms)))}; used under Apache-2.0"
        )
        listed.append((package, version, note))
    for package, version, file, pinned in archives(root):
        group, _, name = package.partition(":")
        reviewed = ANDROID_NATIVE.get(package, (set(), None))[0]
        for entry, content in archive_entries(
            artifact(group, name, version, file, pinned, get, caches)
        ):
            if NOTICE_FILE.search(entry):
                notices.append(
                    (
                        package,
                        version,
                        entry,
                        license_text(content.decode("utf-8", "replace")),
                    )
                )
            if entry.endswith(".so") and Path(entry).name not in reviewed:
                raise NoticesError(
                    f"{package} {version} ships {entry}, native code ANDROID_NATIVE doesn't "
                    "name: find the notices of the code in it, and add them"
                )
    if JNA in {package for package, _, _ in listed}:
        jna = next(version for package, version, _ in listed if package == JNA)
        if jna != LIBFFI["jna"]:
            raise NoticesError(
                f"JNA is {jna}, and libffi's notice was checked for {LIBFFI['jna']}: compare "
                f"native/libffi/LICENSE at JNA's {jna} tag with {LIBFFI['file']}, then update LIBFFI"
            )
    return listed, notices


# --- termlib ---------------------------------------------------------------------------------------------------


def patches(root):
    """Patches and the root-relative files each one changes, in the order they apply."""
    return [
        (path.name, sorted(patch_series.changed_paths(root, path)))
        for path in patch_series.read(root / PATCHES)
    ]


def check_vendor_component(name, record, license_id):
    if record.get("license") != license_id:
        raise NoticesError(
            f"{VENDOR}: set {name}.license to {license_id} to match its LICENSE"
        )
    for field in ("shipped", "security_critical"):
        if record.get(field) is not True:
            raise NoticesError(
                f"{VENDOR}: set {name}.{field} to true for the shipped terminal parser"
            )
    # The CPE dictionary lists libvterm under leonerd and has no entry for termlib.
    cpe = (
        "cpe:2.3:a:leonerd:libvterm:*:*:*:*:*:*:*:*"
        if name == "libvterm"
        else None
    )
    if "cpe" not in record or record["cpe"] != cpe:
        raise NoticesError(
            f"{VENDOR}: set {name}.cpe to its reviewed dictionary value {json.dumps(cpe)}"
        )


def termlib(root):
    package, commit = audit.termlib(root)
    vendor = json.loads((root / VENDOR).read_text())
    if (
        vendor["termlib"]["revision"] != commit
        or vendor["termlib"]["upstream"] != f"https://github.com/{package}"
        or vendor["termlib"]["local_modifications"] != f"{PATCHES}/series"
    ):
        raise NoticesError(
            f"update {VENDOR} to match the termlib gitlink and series"
        )
    version = next(
        row["version"]
        for row in audit_rows(root, "git")
        if row["integrity_reference"] == commit
    )
    submodule = root / audit.TERMLIB
    try:
        license, libvterm = (
            audit.git(submodule, "show", f"{commit}:{path}")
            for path in ("LICENSE", LIBVTERM)
        )
    except audit.AuditError as error:
        raise NoticesError(
            f"{audit.TERMLIB} at {commit}: {error} (is the submodule checked out?)"
        ) from error
    native = vendor["libvterm"]
    provenance = audit.git(
        submodule,
        "show",
        f"{commit}:{native['path_in_termlib']}/README.termlib",
    )
    if not re.search(
        rf"^Bazaar revision: {re.escape(native['revision'])}\b",
        provenance,
        re.MULTILINE,
    ):
        raise NoticesError(
            f"update the libvterm revision in {VENDOR} to match README.termlib"
        )
    if sha256(license) != APACHE:
        raise NoticesError(
            f"{audit.TERMLIB}'s LICENSE is no longer apache.org's Apache License 2.0 text: review it"
        )
    if sha256(libvterm) != LIBVTERM_MIT:
        raise NoticesError(
            "libvterm's LICENSE differs from its reviewed MIT text: review it"
        )
    check_vendor_component("termlib", vendor["termlib"], "Apache-2.0")
    check_vendor_component("libvterm", native, "MIT")
    return {
        "package": package,
        "version": version,
        "commit": commit,
        "apache": license_text(license),
        "libvterm": license_text(libvterm),
        "patches": patches(root),
    }


# --- the file --------------------------------------------------------------------------------------------------


def heading(title, underline="-"):
    return [title, underline * len(title), ""]


def render(
    rust_version, crates, texts, files, artifacts, notices, term, libffi
):
    """The notices' text, its fingerprint line zeroed."""
    texts = {
        key: dict(entry, users=list(entry["users"]))
        for key, entry in texts.items()
    }
    apache = texts.setdefault(
        ("Apache-2.0", words(term["apache"])),
        {
            "id": "Apache-2.0",
            "name": "Apache License 2.0",
            "text": term["apache"],
            "users": [],
        },
    )
    apache["users"] += [
        f"Rust's standard library {rust_version}",
        f"termlib {term['version']}",
        *(f"{package} {version}" for package, version, _ in artifacts),
    ]
    mpl = [
        (name, version)
        for name, version, _, chosen in crates
        if "MPL-2.0" in chosen
    ]
    uniffi = next((version for name, version in mpl if name == "uniffi"), None)
    jna = next(
        (version for package, version, _ in artifacts if package == JNA), None
    )
    lines = [
        *heading("TNTmux third-party notices", "="),
        f"TNTmux is free software under the MIT License, in the LICENSE file of its source code at {SOURCE}. "
        "The app includes the third-party software below, each under its own license; part 5 has every "
        "license's full text.",
        "",
        "scripts/ci/third_party_notices.py generates this file from the build's pins, and CI checks it's "
        "current, so it isn't edited by hand.",
        "Fingerprint: " + "0" * 64,
        "",
        "1. Rust crates, for libtntmux_ffi.so",
        "2. Android libraries",
        "3. termlib, modified",
        "4. Notices from the packages' own files",
        "5. License texts",
        "",
        "",
        *heading("1. Rust crates, for libtntmux_ffi.so"),
        f"The app's Rust library is built with Rust {rust_version}. It includes Rust's standard library, "
        "Copyright (c) The Rust Project Contributors, under Apache-2.0 OR MIT and used under Apache-2.0. The "
        "notices of its parts are in COPYRIGHT-library.html, in each Rust release's share/doc/rust directory, "
        f"as Rust's COPYRIGHT file says (https://github.com/rust-lang/rust/blob/{rust_version}/COPYRIGHT).",
        "",
        "It also includes these crates from crates.io, or code their macros generate:",
        "",
    ]
    for name, version, expression, chosen in crates:
        note = (
            f"; used under {' and '.join(chosen)}"
            if " OR " in expression
            else ""
        )
        lines.append(f"{name} {version}: {expression}{note}")
    if mpl:
        where = (
            ", and in uniffi's repository at its release's tag. The app's Kotlin bindings to the library are "
            "generated from uniffi's MPL-2.0 templates, whose source is there too:"
            if uniffi
            else ":"
        )
        lines += [
            "",
            "The uniffi crates are under the Mozilla Public License 2.0, and TNTmux doesn't modify them. "
            f"Their source code is each crate's on crates.io{where}",
            "",
        ]
        lines += [
            f"https://crates.io/crates/{name}/{version}"
            for name, version in mpl
        ]
        lines += (
            [f"https://github.com/mozilla/uniffi-rs/tree/v{uniffi}"]
            if uniffi
            else []
        )
    lines += [
        "",
        "",
        *heading("2. Android libraries"),
        "The app includes these libraries from Google's Maven repository and Maven Central, all under the "
        "Apache License 2.0:",
        "",
    ]
    lines += [
        f"{package} {version}" + (f": {note}" if note else "")
        for package, version, note in artifacts
    ]
    if notices:
        lines += ["", "Their NOTICE files:"]
        for package, version, entry, text in notices:
            lines += ["", f"{package} {version}, {entry}:", "", text]
    lines += [
        "",
        "",
        *heading("3. termlib, modified"),
        f"termlib {term['version']} (https://github.com/{term['package']}, commit {term['commit']}) is under "
        "the Apache License 2.0. TNTmux changes it with the patches in android/termlib/patches/ of its source "
        "code, which change these files:",
        "",
    ]
    for name, changed in term["patches"]:
        lines.append(f"{name}: {', '.join(changed)}")
    lines += [
        "",
        "termlib includes libvterm, in part 4.",
        "",
        "",
        *heading("4. Notices from the packages' own files"),
        "Package metadata doesn't give these: the C code packages bundle, and notices the license texts in "
        "part 5 don't carry. They come from the packages' own files.",
        "",
    ]
    for name, version, covers, file, text in files:
        lines += [f"{name} {version}'s {file}, for {covers}:", "", text, ""]
    if jna is not None:
        lines += [
            f"libffi, in JNA {jna}'s native library ({LIBFFI['source']}):",
            "",
            libffi,
            "",
        ]
    lines += [
        f"libvterm, in termlib {term['version']}; TNTmux's patches to lib/src/main/cpp/libvterm change it:",
        "",
        term["libvterm"],
        "",
        "",
        *heading("5. License texts"),
        "Each license's text, and what's under it. Crates often ship their own copy of a license, with "
        "their copyright or other changes in it, so one license can appear more than once.",
        "",
    ]
    order = sorted(
        texts.values(),
        key=lambda entry: (
            entry["id"],
            -len(entry["users"]),
            sorted(entry["users"]),
        ),
    )
    for number, entry in enumerate(order, 1):
        users = sorted(set(entry["users"]), key=str.lower)
        lines += [
            "=" * 40,
            f"License {number} of {len(order)}: {entry['name']} ({entry['id']})",
            f"For: {', '.join(users)}",
            "",
            entry["text"],
            "",
            "",
        ]
    return "\n".join(lines).rstrip("\n") + "\n"


def generate(root=ROOT, about=None, get=audit.fetch, caches=None):
    """Writes THIRD_PARTY_NOTICES; {what it counts}. `about` is cargo-about's JSON, which tests give."""
    stale = audit.check(root)
    if stale:
        raise NoticesError(
            f"the notices read the dependency audit, which isn't current: {stale[0]}"
        )
    targets = [TARGETS[abi] for abi in abis(root)]
    crates, texts, files = rust(
        root, cargo_about(root, targets) if about is None else about
    )
    artifacts, notices = android(root, get, caches)
    term = termlib(root)
    rust_version = tomllib.loads((root / "rust-toolchain.toml").read_text())[
        "toolchain"
    ]["channel"]
    libffi = license_text((root / LIBFFI["file"]).read_text())
    text = render(
        rust_version, crates, texts, files, artifacts, notices, term, libffi
    )
    text = FINGERPRINT.sub(
        "Fingerprint: " + fingerprint(made_from(root), text), text, count=1
    )
    partial = root / (NOTICES + ".partial")
    partial.write_text(text)
    os.replace(partial, root / NOTICES)
    return {
        "crates": len(crates),
        "artifacts": len(artifacts),
        "NOTICE files": len(notices),
        "bytes": len(text.encode()),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument(
        "--check", action="store_true", help="offline: whether it's current"
    )
    args = parser.parse_args()
    if args.check:
        problems = check()
        print("\n".join(problems) or f"{NOTICES}: OK")
        return 1 if problems else 0
    try:
        counts = generate()
    except (NoticesError, audit.AuditError, patch_series.PatchError) as error:
        print(f"{NOTICES}: {error}", file=sys.stderr)
        return 1
    print(
        f"{NOTICES}: "
        + ", ".join(f"{value} {name}" for name, value in counts.items())
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
