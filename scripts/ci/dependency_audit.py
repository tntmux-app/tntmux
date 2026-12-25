#!/usr/bin/env python3
"""The dependency audit, docs/dependency-audit.csv: every crate in Cargo.lock, every artifact the app ships
(SHIPPED: its runtime classpath and desugaring library), and termlib's pinned commit, each with its publication
time, license, and integrity (docs/practices/dependencies.md; docs/dependency-vetting.md).

  dependency_audit.py          after any dependency change: keeps the rows that still match, fetches new or
                               changed ones from crates.io, Google's Maven and Maven Central, drops the rest
  dependency_audit.py --all    fetches every row again, re-checking yanks and licenses
  dependency_audit.py --check  offline: what no longer matches the lockfiles (test_dependency_audit runs it)

What it fetches is checked against what the build verifies: a crate's crates.io checksum must be Cargo.lock's
(or the pinned upstream archive in patches/manifest.json for a committed [patch] replacement),
and an artifact's .module or .pom must have the SHA-256 that android/gradle/verification-metadata.xml pins.
Gradle pins only one of the two for most artifacts, usually the .module. An artifact's licenses are read from
its POM, so where the POM itself isn't pinned they rest on HTTPS from the repository that served the pinned file.
A crate's license is `cargo deny`'s to check (deny.toml); an artifact's is this check's, against the same
allowlist. A failed fetch writes nothing."""

import argparse
import csv
from datetime import datetime, timezone
import email.utils
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import tomllib
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

import source_patches

ROOT = Path(__file__).resolve().parents[2]
AUDIT = "docs/dependency-audit.csv"
COLUMNS = [
    "ecosystem",
    "package",
    "version",
    "published_utc",
    "license_metadata",
    "upstream_evidence",
    "integrity_reference",
]
LOCKFILE = "android/app/gradle.lockfile"
# What the release APK packages (the debug APK's is the same), and the desugaring library it would add.
SHIPPED = {"releaseRuntimeClasspath", "coreLibraryDesugaring"}
VERIFICATION = "android/gradle/verification-metadata.xml"
TERMLIB = "third_party/termlib"
# Submodules nothing ships, which the audit leaves out. Any other submodule fails until it's audited or named here.
NOT_SHIPPED = {
    "third_party/android-skills": "agent skill packs, read by agents working in this repository"
}
CRATES_IO = "registry+https://github.com/rust-lang/crates.io-index"
# google() and mavenCentral(), in settings.gradle.kts's order
REPOSITORIES = (
    "https://dl.google.com/dl/android/maven2",
    "https://repo.maven.apache.org/maven2",
)
USER_AGENT = "tntmux-dependency-audit (+https://github.com/tntmux-app/tntmux)"
CRATES_IO_INTERVAL = 1.0  # seconds between requests: crates.io's crawler policy
HINT = "run python3 scripts/ci/dependency_audit.py"
# POM license names as publishers spell them, in SPDX. A name not here fails until it's reviewed and added.
LICENSE_NAMES = {
    "Apache 2.0": "Apache-2.0",
    "Apache License 2.0": "Apache-2.0",
    "Apache License, Version 2.0": "Apache-2.0",
    "Apache-2.0": "Apache-2.0",
    "The Apache License, Version 2.0": "Apache-2.0",
    "The Apache Software License, Version 2.0": "Apache-2.0",
    "LGPL-2.1-or-later": "LGPL-2.1-or-later",
    "MIT": "MIT",
    "MIT License": "MIT",
    "The MIT License": "MIT",
}
# Reviewed choices of one term from an artifact's alternatives: JNA is LGPL-2.1-or-later or Apache-2.0.
CHOICES = {"net.java.dev.jna:jna": "Apache-2.0"}


class AuditError(Exception):
    pass


class NotFound(AuditError):
    pass


class Unreachable(AuditError):
    """A registry that didn't answer: the run stops, since every other fetch would wait out its timeout too."""


# --- what the build pins --------------------------------------------------------------------------------------


def git(root, *args):
    result = subprocess.run(
        ["git", "-C", str(root), *args], capture_output=True, text=True
    )
    if result.returncode:
        raise AuditError(
            f"git {' '.join(args)}: {result.stderr.strip() or f'exit {result.returncode}'}"
        )
    return result.stdout


def members(root):
    """The workspace's own crates, by name, from the root Cargo.toml's members."""
    names = set()
    for member in tomllib.loads((root / "Cargo.toml").read_text())["workspace"][
        "members"
    ]:
        if any(c in member for c in "*?["):
            raise AuditError(
                f"Cargo.toml: the workspace member {member!r} is a glob; list each crate"
            )
        names.add(
            tomllib.loads((root / member / "Cargo.toml").read_text())[
                "package"
            ]["name"]
        )
    return names


def crates(root):
    """{name, version: upstream checksum} for registry packages and declared source-patch replacements."""
    ours = members(root)
    entries = source_patches.records(root)
    patched = {
        (entry["package"], entry["version"]): (name, entry)
        for name, entry in entries.items()
    }
    if len(patched) != len(entries):
        raise AuditError(
            "source patches must identify distinct package/version pairs"
        )
    source_patches.check(root)
    sections = tomllib.loads((root / "Cargo.toml").read_text()).get("patch", {})
    overrides = sections.get("crates-io", {})
    if sections.keys() - {"crates-io"} or overrides.keys() != entries.keys():
        raise AuditError(
            f"Cargo's [patch.crates-io] must match {source_patches.MANIFEST}"
        )
    pinned = {}
    for package in tomllib.loads((root / "Cargo.lock").read_text())["package"]:
        source = package.get("source")
        if source is None:
            key = (package["name"], package["version"])
            if key in patched:
                name, entry = patched[key]
                expected = {
                    "path": source_patches.output(root, name, entry)
                    .relative_to(root)
                    .as_posix()
                }
                if name != entry["package"]:
                    expected["package"] = entry["package"]
                if overrides.get(name) != expected:
                    raise AuditError(
                        f"{name}: Cargo's [patch.crates-io] must select {expected}"
                    )
                pinned[key] = entry["sha256"]
            elif package["name"] not in ours:
                raise AuditError(
                    f"Cargo.lock: {package['name']} {package['version']} is a path crate that the root "
                    "Cargo.toml's workspace members don't list; list it there if it's ours, since the "
                    f"audit otherwise requires a record in {source_patches.MANIFEST}"
                )
            continue
        if source != CRATES_IO:
            raise AuditError(
                f"Cargo.lock: {package['name']} {package['version']} comes from {source}, which the "
                "audit doesn't cover"
            )
        pinned[package["name"], package["version"]] = package["checksum"]
    return pinned


def verification(root):
    """`{(group, name, version): {filename: SHA-256}}` from Gradle's verification metadata."""
    ns = "{https://schema.gradle.org/dependency-verification}"
    pins = {}
    for component in (
        ET.parse(root / VERIFICATION).getroot().iter(ns + "component")
    ):
        files = pins.setdefault(
            (
                component.get("group"),
                component.get("name"),
                component.get("version"),
            ),
            {},
        )
        for artifact in component.findall(ns + "artifact"):
            sha = artifact.find(
                ns + "sha256"
            )  # None where only another checksum or a signature is pinned
            files[artifact.get("name")] = (
                sha.get("value") if sha is not None else None
            )
    return pins


def main_file(name, version, files):
    """The artifact's own file: its AAR or JAR, or else the metadata of a platform root or a multiplatform one."""
    for extension in (".aar", ".jar", ".module", ".pom"):
        if f"{name}-{version}{extension}" in files:
            return f"{name}-{version}{extension}"
    return None


def artifacts(root):
    """{group:name, version: SHA-256 of its main file} for what the app ships."""
    pins = verification(root)
    pinned = {}
    for line in (root / LOCKFILE).read_text().splitlines():
        if not line or line.startswith("#") or line.startswith("empty="):
            continue
        coordinate, _, configurations = line.partition("=")
        if coordinate.count(":") != 2 or not configurations:
            raise AuditError(f"{LOCKFILE}: an unexpected line {line[:80]!r}")
        if not SHIPPED & set(configurations.split(",")):
            continue
        group, name, version = coordinate.split(":")
        files = pins.get((group, name, version), {})
        main = main_file(name, version, files)
        if main is None or files[main] is None:
            raise AuditError(
                f"{VERIFICATION} pins no SHA-256 for a file of {coordinate}"
            )
        pinned[f"{group}:{name}", version] = files[main]
    return pinned


def termlib(root):
    """(package, commit) of termlib's submodule: its upstream's owner/name, and the gitlink. Every other
    submodule must be one that ships nothing."""
    gitlinks = {}
    for entry in git(root, "ls-files", "-s").splitlines():
        meta, _, path = entry.partition("\t")
        if meta.startswith("160000 "):
            gitlinks[path] = meta.split()[1]
    for path in sorted(gitlinks.keys() - {TERMLIB} - NOT_SHIPPED.keys()):
        raise AuditError(
            f"the submodule {path} isn't in the audit; audit it, or name it in "
            "dependency_audit.NOT_SHIPPED if nothing ships from it"
        )
    if TERMLIB not in gitlinks:
        raise AuditError(f"{TERMLIB} isn't a submodule")
    if not (root / ".gitmodules").exists():
        raise AuditError(
            f".gitmodules is missing, so {TERMLIB}'s upstream is unknown"
        )
    url = git(
        root, "config", "-f", ".gitmodules", "--get", f"submodule.{TERMLIB}.url"
    ).strip()
    match = re.fullmatch(
        r"https://github\.com/([\w.-]+/[\w.-]+?)(?:\.git)?", url
    )
    if not match:
        raise AuditError(
            f".gitmodules: {TERMLIB}'s url {url!r} isn't a GitHub repository"
        )
    return match.group(1), gitlinks[TERMLIB]


def expected(root):
    """{(ecosystem, package, version): integrity}. termlib's version is its tag, which the check can't see
    offline, so its key holds "" and its row is matched by its commit."""
    rows = {
        ("cargo", name, version): checksum
        for (name, version), checksum in crates(root).items()
    }
    rows.update(
        {
            ("maven", package, version): sha
            for (package, version), sha in artifacts(root).items()
        }
    )
    package, commit = termlib(root)
    rows["git", package, ""] = commit
    return rows


def key(row):
    return (
        row["ecosystem"],
        row["package"],
        "" if row["ecosystem"] == "git" else row["version"],
    )


# --- the check -----------------------------------------------------------------------------------------------


def read(root):
    path = root / AUDIT
    if not path.exists():
        return None, []
    with path.open(newline="") as handle:
        reader = csv.DictReader(handle)
        return reader.fieldnames, list(reader)


def allowed_licenses(root):
    return set(
        tomllib.loads((root / "deny.toml").read_text())["licenses"]["allow"]
    )


def license_problems(package, metadata, allowed):
    names = [name for name in metadata.split("; ") if name]
    if not names:
        return [f"{package} has no license"]
    unknown = [name for name in names if name not in LICENSE_NAMES]
    if unknown:
        return [
            f"{package}: the license name {name!r} isn't reviewed (dependency_audit.LICENSE_NAMES)"
            for name in unknown
        ]
    terms = [LICENSE_NAMES[name] for name in names]
    choice = CHOICES.get(package)
    if choice is not None:
        return (
            []
            if choice in terms and choice in allowed
            else [
                f"{package}: its reviewed choice {choice} is "
                f"no longer among {terms} or allowed"
            ]
        )
    return [
        f"{package}: {term} isn't an allowed license (deny.toml)"
        for term in terms
        if term not in allowed
    ]


PUBLISHED = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z")


def evidence(row):
    """Where a row's facts come from: the URL the generator fetched them from, or termlib's commit."""
    ecosystem, package, version = (
        row["ecosystem"],
        row["package"],
        row["version"],
    )
    if ecosystem == "cargo":
        return {f"https://crates.io/api/v1/crates/{package}/{version}"}
    if ecosystem == "maven":
        group, _, name = package.partition(":")
        return {
            f"{repository}/{pom_path(group, name, version)}"
            for repository in REPOSITORIES
        }
    return {f"https://github.com/{package}/commit/{row['integrity_reference']}"}


def row_problems(row, integrity, allowed):
    """What's wrong with one row that the build still pins; a plain run fetches such a row again."""
    k = key(row)
    if None in row or any(not row.get(column) for column in COLUMNS):
        return [f"{describe(k)} has an empty or extra column"]
    problems = []
    if row["integrity_reference"] != integrity:
        problems.append(
            f"{describe(k)}: the audit records {row['integrity_reference']}, the build pins {integrity}"
        )
    if row["upstream_evidence"] not in evidence(row):
        problems.append(
            f"{describe(k)}: its evidence {row['upstream_evidence']} isn't where its facts come from"
        )
    if not PUBLISHED.fullmatch(row["published_utc"]):
        problems.append(
            f"{describe(k)}: its publication time {row['published_utc']!r} isn't a UTC timestamp"
        )
    if row["ecosystem"] == "maven":
        problems += license_problems(
            row["package"], row["license_metadata"], allowed
        )
    return problems


def check(root=ROOT):
    """Every way the audit no longer matches what the build pins, each with the command that fixes it."""
    root = Path(root)
    try:
        want = expected(root)
        allowed = allowed_licenses(root)
    except (
        AuditError,
        source_patches.PatchError,
        KeyError,
        OSError,
        json.JSONDecodeError,
        ET.ParseError,
        tomllib.TOMLDecodeError,
    ) as error:
        return [f"{error}: fix it, then {HINT}"]
    fields, rows = read(root)
    if fields is None:
        return [f"{AUDIT} is missing: {HINT}"]
    if (
        fields != COLUMNS
    ):  # its rows can't be read by column; the generator writes it afresh
        return [f"{AUDIT}'s columns are {fields}, not {COLUMNS}: {HINT}"]
    problems = []
    have = {}
    for row in rows:
        if key(row) in have:
            problems.append(f"{describe(key(row))} is listed twice")
        have[key(row)] = row
    problems += [
        f"{describe(k)} isn't in the audit"
        for k in sorted(want.keys() - have.keys())
    ]
    problems += [
        f"{describe(k)} is in the audit but no longer pinned"
        for k in sorted(have.keys() - want.keys())
    ]
    for k in sorted(want.keys() & have.keys()):
        problems += row_problems(have[k], want[k], allowed)
    if rows != sorted(rows, key=order):
        problems.append(f"{AUDIT} isn't in order")
    return [f"{problem}: {HINT}" for problem in problems]


def describe(k):
    ecosystem, package, version = k
    return f"{ecosystem} {package}" + (f" {version}" if version else "")


def order(row):
    return row["ecosystem"], row["package"], row["version"]


# --- fetching ------------------------------------------------------------------------------------------------

_last_request = {}


def fetch(url):
    """(body, Last-Modified) of an https URL; NotFound for a 404. crates.io gets one request a second."""
    host = urllib.parse.urlsplit(url).hostname
    if host == "crates.io":
        wait = (
            _last_request.get(host, 0) + CRATES_IO_INTERVAL - time.monotonic()
        )
        if wait > 0:
            time.sleep(wait)
        _last_request[host] = time.monotonic()
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        # ast-grep-ignore: python-download -- metadata only: the audit checks what it reads against pinned hashes
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.read(), response.headers.get("Last-Modified")
    except urllib.error.HTTPError as error:
        if error.code == 404:
            raise NotFound(f"{url}: not found") from error
        raise Unreachable(f"{url}: HTTP {error.code}") from error
    except (
        OSError,
        http.client.HTTPException,
    ) as error:  # URLError, timeouts, resets, truncated bodies
        raise Unreachable(f"{url}: {error!r}") from error


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def cargo_row(name, version, checksum, get=fetch):
    url = f"https://crates.io/api/v1/crates/{name}/{version}"
    body, _ = get(url)
    published = json.loads(body)["version"]
    if published["num"] != version:
        raise AuditError(f"{url} describes version {published['num']}")
    if published["yanked"]:
        raise AuditError(f"crate {name} {version} is yanked")
    if published["checksum"] != checksum:
        raise AuditError(
            f"crate {name} {version}: crates.io's checksum {published['checksum']} isn't Cargo.lock's"
        )
    if not published.get("license"):
        raise AuditError(f"crate {name} {version} declares no license")
    return dict(
        zip(
            COLUMNS,
            (
                "cargo",
                name,
                version,
                published["created_at"],
                published["license"],
                url,
                checksum,
            ),
        )
    )


def local(tag):
    return tag.rpartition("}")[2]


def child(element, name):
    return next((c for c in element if local(c.tag) == name), None)


def text(element, name):
    found = child(element, name) if element is not None else None
    return (
        " ".join(found.text.split())
        if found is not None and found.text
        else None
    )


def find(path, get):
    """(repository, body, Last-Modified) of the first repository that has the file, in Gradle's order."""
    for repository in REPOSITORIES:
        try:
            body, modified = get(f"{repository}/{path}")
            return repository, body, modified
        except NotFound:
            continue
    raise AuditError(f"no repository has {path}")


def pom_path(group, name, version):
    return f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.pom"


def pom_licenses(pom, pins, get, depth=0):
    """A POM's license names, or its nearest parent's: a parent pinned in the verification metadata must
    match its pin."""
    project = ET.fromstring(pom)
    licenses = child(project, "licenses")
    names = (
        [
            text(entry, "name")
            for entry in licenses
            if local(entry.tag) == "license"
        ]
        if licenses is not None
        else []
    )
    if any(names):
        return [name for name in names if name]
    parent = child(project, "parent")
    if parent is None or depth >= 5:
        return []
    coordinate = (
        text(parent, "groupId"),
        text(parent, "artifactId"),
        text(parent, "version"),
    )
    _, body, _ = find(pom_path(*coordinate), get)
    pinned = pins.get(coordinate, {}).get(
        f"{coordinate[1]}-{coordinate[2]}.pom"
    )
    if pinned is not None and sha256(body) != pinned:
        raise AuditError(
            f"parent POM {':'.join(coordinate)} doesn't match its pin"
        )
    return pom_licenses(body, pins, get, depth + 1)


def utc(http_date):
    if not http_date:
        raise AuditError("a POM came without Last-Modified")
    return (
        email.utils.parsedate_to_datetime(http_date)
        .astimezone(timezone.utc)
        .strftime("%Y-%m-%dT%H:%M:%S.000Z")
    )


def maven_row(package, version, pins, get=fetch):
    group, name = package.split(":")
    files = pins[group, name, version]
    pom = pom_path(group, name, version)
    repository, body, modified = find(pom, get)
    checked = False
    for extension in (".module", ".pom"):
        file = f"{name}-{version}{extension}"
        if files.get(file):
            data = (
                body
                if extension == ".pom"
                else get(f"{repository}/{pom[:-4]}{extension}")[0]
            )
            if sha256(data) != files[file]:
                raise AuditError(
                    f"{repository}/{pom[:-4]}{extension} doesn't match its pin"
                )
            checked = True
    if not checked:
        raise AuditError(
            f"{VERIFICATION} pins neither the .module nor the .pom of {package} {version}"
        )
    licenses = pom_licenses(body, pins, get)
    if not licenses:
        raise AuditError(f"{package} {version}'s POM names no license")
    return dict(
        zip(
            COLUMNS,
            (
                "maven",
                package,
                version,
                utc(modified),
                "; ".join(licenses),
                f"{repository}/{pom}",
                files[main_file(name, version, files)],
            ),
        )
    )


def termlib_row(root):
    """termlib's row: its version is the tag at its commit, or `git describe`'s name for a commit after one. Its
    publication time is that release tag's, when annotated (a release commit's own dates can be earlier), else the
    commit's."""
    package, commit = termlib(root)
    submodule = root / TERMLIB
    try:
        version = git(submodule, "describe", "--tags", commit).strip()
        date = (
            git(
                submodule,
                "for-each-ref",
                "--format=%(taggerdate:iso-strict)",
                f"refs/tags/{version}",
            ).strip()
            or git(submodule, "show", "-s", "--format=%cI", commit).strip()
        )
        license_text = git(submodule, "show", f"{commit}:LICENSE")
    except AuditError as error:
        raise AuditError(
            f"{TERMLIB} at {commit}: {error} (is the submodule checked out, with its tags?)"
        ) from error
    if not re.match(
        r"\s*Apache License\s+Version 2\.0, January 2004", license_text
    ):
        raise AuditError(f"{TERMLIB}'s LICENSE isn't the Apache License 2.0")
    published = (
        datetime.fromisoformat(date)
        .astimezone(timezone.utc)
        .strftime("%Y-%m-%dT%H:%M:%SZ")
    )
    return dict(
        zip(
            COLUMNS,
            (
                "git",
                package,
                version,
                published,
                "Apache-2.0",
                f"https://github.com/{package}/commit/{commit}",
                commit,
            ),
        )
    )


def generate(root=ROOT, everything=False, get=fetch, log=print):
    """Writes the audit: rows that still match are kept unless `everything`, the rest fetched. A row that
    fails (a yanked crate, a file that differs from its pin) fails the run, after every other row is tried,
    so one run lists them all; a registry that doesn't answer stops it at once."""
    root = Path(root)
    want = expected(root)
    allowed = allowed_licenses(root)
    fields, rows = read(root)
    keep = (
        {}
        if everything or fields != COLUMNS
        else {
            key(row): row
            for row in rows
            if key(row) in want
            and not row_problems(row, want[key(row)], allowed)
        }
    )
    pins = verification(root)
    out = []
    failures = []
    fetched = 0
    for k in sorted(want):
        if k in keep:
            out.append(keep[k])
            continue
        ecosystem, package, version = k
        try:
            if ecosystem == "cargo":
                out.append(cargo_row(package, version, want[k], get))
            elif ecosystem == "maven":
                out.append(maven_row(package, version, pins, get))
            else:
                out.append(termlib_row(root))
        except Unreachable:
            raise
        except (
            AuditError,
            KeyError,
            ValueError,
            ET.ParseError,
        ) as error:  # ValueError: JSON that isn't
            failures.append(f"{describe(k)}: {error}")
        fetched += 1
        if fetched % 25 == 0:
            log(f"fetched {fetched}…")
    if failures:
        raise AuditError("\n".join(failures))
    write(root, sorted(out, key=order))
    log(
        f"{AUDIT}: {len(out)} rows, {fetched} fetched, {len(out) - fetched} kept"
    )


def write(root, rows):
    buffer = io.StringIO()
    writer = csv.DictWriter(
        buffer, fieldnames=COLUMNS, quoting=csv.QUOTE_ALL, lineterminator="\n"
    )
    writer.writeheader()
    writer.writerows(rows)
    path = root / AUDIT
    path.parent.mkdir(parents=True, exist_ok=True)
    partial = path.with_name(path.name + ".partial")
    partial.write_text(buffer.getvalue())
    os.replace(partial, path)


def main():
    parser = argparse.ArgumentParser(
        description=__doc__,
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--all", action="store_true", help="fetch every row again"
    )
    mode.add_argument(
        "--check",
        action="store_true",
        help="offline: list what no longer matches",
    )
    args = parser.parse_args()
    if not args.check:
        try:
            generate(everything=args.all)
        except AuditError as error:
            raise SystemExit(f"dependency_audit: nothing written:\n{error}")
    problems = check()
    for problem in problems:
        print(problem, file=sys.stderr)
    raise SystemExit(1 if problems else 0)


if __name__ == "__main__":
    main()
