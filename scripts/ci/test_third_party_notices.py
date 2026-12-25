"""THIRD_PARTY_NOTICES is current with what it's made from, and its generator lists what the app ships with each
license's text, failing on what it can't give notices for (third_party_notices.py)."""

import hashlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import tomllib
import unittest
from unittest import mock
import zipfile

import dependency_audit as audit
import test_dependency_audit as audit_fixture
import patch_series
import third_party_notices as notices

APACHE_TEXT = (
    "Apache License\nVersion 2.0, January 2004\n\nTERMS AND CONDITIONS\n"
)
MIT_TEXT = "MIT License\n\nCopyright (c) 2020 Someone\r\n\nPermission is hereby granted   \n"
LIBVTERM = "The MIT License\n\nCopyright (c) 2008 libvterm's author\n"
LIBFFI = "libffi - Copyright (c) 1996-2022 libffi's authors\n"
FFI_INPUTS = (
    "# The library\ncrate=tntmux-ffi\nlibrary=tntmux_ffi\nabis=arm64-v8a x86_64\n"
    "build=build -p tntmux-ffi --release --locked\ncargoNdk=4.1.2\n"
)
KOTLIN_NAME = "0001-kotlin-fix.patch"
NATIVE_NAME = "0002-native-scroll.patch"
SERIES = KOTLIN_NAME + "\n" + NATIVE_NAME + "\n"


def diff(path):
    return (
        f"diff --git a/{path} b/{path}\n--- a/{path}\n+++ b/{path}\n"
        "@@ -1 +1 @@\n-old\n+new // TNTmux: change the value.\n"
    )


KOTLIN_PATCH = diff("lib/src/main/java/org/connectbot/terminal/Terminal.kt")
NATIVE_PATCH = diff("lib/src/main/cpp/libvterm/src/screen.c")


def sha256(data):
    return hashlib.sha256(
        data if isinstance(data, bytes) else data.encode()
    ).hexdigest()


def archive(files):
    """A zip's bytes, from {entry: bytes}: the same for the same entries, whenever it's made. Each entry has a fixed
    time, not the clock's, so the archive a test pins, caches and hashes is one archive even as the clock passes a zip's
    2-second step between them."""
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as handle:
        for name, data in files.items():
            handle.writestr(
                zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0)), data
            )
    return buffer.getvalue()


def crate(
    name,
    version,
    expression,
    manifest,
    source=audit.CRATES_IO,
    build=(),
    links=None,
):
    return {
        "license": expression,
        "package": {
            "name": name,
            "version": version,
            "source": source,
            "license": expression,
            "links": links,
            "manifest_path": manifest,
            "dependencies": [
                {"name": dependency, "kind": "build"} for dependency in build
            ],
        },
    }


def license_entry(spdx, name, text, *users):
    return {
        "id": spdx,
        "name": name,
        "text": text,
        "used_by": [
            {"crate": {"name": user, "version": version}}
            for user, version in users
        ],
    }


class Fixture(audit_fixture.Fixture):
    """The audit's fixture, with what the notices are also made from: an AAR, termlib's repository, its
    patches, and the curated files."""

    def setUp(self):
        super().setUp()
        self.enterContext(
            mock.patch.object(notices, "APACHE", sha256(APACHE_TEXT))
        )
        self.enterContext(
            mock.patch.object(notices, "LIBVTERM_MIT", sha256(LIBVTERM))
        )
        self.write("rust-toolchain.toml", '[toolchain]\nchannel = "1.99.0"\n')
        self.write(notices.LIBFFI["file"], LIBFFI)
        self.write(notices.FFI_INPUTS, FFI_INPUTS)
        self.write(f"{notices.PATCHES}/series", SERIES)
        self.write(f"{notices.PATCHES}/0001-kotlin-fix.patch", KOTLIN_PATCH)
        self.write(f"{notices.PATCHES}/0002-native-scroll.patch", NATIVE_PATCH)
        self.aar = archive(
            {
                "classes.jar": archive(
                    {"META-INF/NOTICE.txt": b"core's notice\r\n"}
                ),
                "AndroidManifest.xml": b"<manifest/>",
            }
        )
        self.pin_aar(self.aar)
        self.edit_row(2, integrity_reference=sha256(self.aar))
        self.cache = self.root / "gradle-cache"
        self.cache_aar(self.aar)
        self.commit = self.termlib_repository(
            {
                "LICENSE": APACHE_TEXT,
                notices.LIBVTERM: LIBVTERM,
                "lib/src/main/cpp/libvterm/README.termlib": "Bazaar revision: 847\n",
            }
        )
        self.about = {
            "crates": [
                self.crate("ours", "0.1.0", "MIT", source=None),
                self.crate("serde", "1.0.0", "MIT OR Apache-2.0"),
            ],
            "licenses": [
                license_entry(
                    "Apache-2.0",
                    "Apache License 2.0",
                    APACHE_TEXT,
                    ("serde", "1.0.0"),
                ),
                license_entry(
                    "MIT", "MIT License", MIT_TEXT, ("ours", "0.1.0")
                ),
            ],
        }
        self.tree = {("ours", "0.1.0"), ("serde", "1.0.0")}
        self.enterContext(
            mock.patch.object(
                notices, "linked", lambda root, targets: self.tree
            )
        )

    def crate(self, name, version, expression, files=None, **fields):
        """cargo-about's record of a crate, with its source directory in the fixture's registry holding [files]."""
        directory = self.root / "registry" / f"{name}-{version}"
        directory.mkdir(parents=True, exist_ok=True)
        for file, text in (files or {}).items():
            (directory / file).write_text(text)
        return crate(
            name, version, expression, str(directory / "Cargo.toml"), **fields
        )

    def pin_aar(self, data):
        self.write(
            audit.VERIFICATION,
            audit_fixture.VERIFICATION.replace(audit_fixture.AAR, sha256(data)),
        )

    def cache_aar(self, data):
        path = (
            self.cache / f"androidx.core/core/1.0.0/{'0' * 40}/core-1.0.0.aar"
        )
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)

    def termlib_repository(self, files):
        repository = self.root / audit.TERMLIB
        for path, text in files.items():
            (repository / path).parent.mkdir(parents=True, exist_ok=True)
            (repository / path).write_text(text)
        for args in (
            ("init", "-q"),
            ("add", "-A"),
            (
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@example.com",
                "commit",
                "-qm",
                "termlib",
            ),
        ):
            subprocess.run(
                ["git", "-C", str(repository), *args],
                check=True,
                capture_output=True,
            )
        commit = subprocess.run(
            ["git", "-C", str(repository), "rev-parse", "HEAD"],
            check=True,
            capture_output=True,
            text=True,
        ).stdout.strip()
        self.pin_termlib(commit)
        self.edit_row(
            1,
            integrity_reference=commit,
            upstream_evidence=f"https://github.com/connectbot/termlib/commit/{commit}",
        )
        vendor = json.loads((notices.ROOT / notices.VENDOR).read_text())
        vendor["termlib"]["revision"] = commit
        self.write(notices.VENDOR, json.dumps(vendor))
        return commit

    def generate(self, get=None):
        return notices.generate(
            self.root,
            about=self.about,
            get=get or audit_fixture.Registry({}),
            caches=[self.cache],
        )

    def text(self):
        return (self.root / notices.NOTICES).read_text()

    def assertFails(self, needle, get=None):
        """generate() fails with [needle] in its message, and leaves the file as it was."""
        path = self.root / notices.NOTICES
        before = path.read_text() if path.exists() else None
        with self.assertRaises(
            (notices.NoticesError, patch_series.PatchError)
        ) as caught:
            self.generate(get)
        self.assertIn(needle, str(caught.exception))
        self.assertEqual(before, path.read_text() if path.exists() else None)


class CheckTest(Fixture):
    def setUp(self):
        super().setUp()
        self.generate()

    def assertCurrent(self):
        self.assertEqual([], notices.check(self.root))

    def assertStale(self, needle="is out of date, or was edited by hand"):
        problems = notices.check(self.root)
        self.assertEqual(1, len(problems), problems)
        self.assertIn(needle, problems[0])
        self.assertIn(notices.HINT, problems[0])

    def test_generated_notices_are_current(self):
        self.assertCurrent()

    def test_a_change_to_any_input_makes_them_stale(self):
        changes = [
            (
                "Cargo.lock",
                audit_fixture.LOCK.replace(
                    'version = "1.0.0"', 'version = "1.0.1"'
                ),
            ),
            (
                "crates/ours/Cargo.toml",
                '[package]\nname = "ours"\nversion = "0.1.0"\n[features]\nx = []\n',
            ),
            ("deny.toml", '[licenses]\nallow = ["MIT", "Apache-2.0", "ISC"]\n'),
            ("rust-toolchain.toml", '[toolchain]\nchannel = "1.100.0"\n'),
            (notices.LIBFFI["file"], LIBFFI + "more\n"),
            (notices.FFI_INPUTS, FFI_INPUTS.replace(" x86_64", "")),
            (
                f"{notices.PATCHES}/0001-kotlin-fix.patch",
                KOTLIN_PATCH + "+more\n",
            ),
            (f"{notices.PATCHES}/native-merge.patch", NATIVE_PATCH),
            (notices.CARGO_CONFIG, '[build]\nrustflags = ["--cfg", "x"]\n'),
        ]
        for path, text in changes:
            with self.subTest(path):
                before = (
                    (self.root / path).read_text()
                    if (self.root / path).exists()
                    else None
                )
                self.write(path, text)
                self.assertStale()
                if before is None:
                    (self.root / path).unlink()
                else:
                    self.write(path, before)
                self.assertCurrent()

    def test_another_archive_pinned_for_an_artifact_makes_them_stale(self):
        self.write(
            audit.VERIFICATION,
            (self.root / audit.VERIFICATION)
            .read_text()
            .replace(
                '<artifact name="core-1.0.0.module">',
                f'<artifact name="core-lint.jar"><sha256 value="{"e" * 64}"/></artifact>\n'
                '         <artifact name="core-1.0.0.module">',
            ),
        )
        self.assertStale()

    def test_an_artifact_bump_a_license_and_a_termlib_bump_make_them_stale(
        self,
    ):
        self.pin_aar(self.aar + b"changed")
        self.assertStale()
        self.pin_aar(self.aar)
        self.edit_row(2, license_metadata="Apache-2.0")
        self.assertStale()
        self.edit_row(
            2, license_metadata="The Apache Software License, Version 2.0"
        )
        self.assertCurrent()
        self.pin_termlib("e" * 40)
        self.assertStale()

    def test_how_the_audit_reads_licenses_is_an_input_too(self):
        with mock.patch.dict(audit.CHOICES, {"org.example:dual": "MIT"}):
            self.assertStale()
        with mock.patch.dict(
            audit.LICENSE_NAMES, {"The Example License": "MIT"}
        ):
            self.assertStale()
        self.assertCurrent()

    def test_what_the_app_doesnt_ship_leaves_them_current(self):
        self.write(
            audit.LOCKFILE,
            audit_fixture.GRADLE_LOCK.replace("junit:4.13", "junit:4.14"),
        )
        self.edit_row(
            0, published_utc="2026-02-02T00:00:00Z"
        )  # a crate's row, which they don't read
        self.write(
            f"{notices.PATCHES}/notes.txt", "an editor's leftover\n"
        )  # the build applies only patches
        self.assertCurrent()

    def test_an_edit_by_hand_makes_them_stale(self):
        self.write(
            notices.NOTICES, self.text().replace("serde 1.0.0", "serde 1.0.9")
        )
        self.assertStale()

    def test_missing_notices_or_fingerprint_or_inputs_are_reported(self):
        self.write(
            notices.NOTICES,
            notices.FINGERPRINT.sub("Fingerprint: none", self.text()),
        )
        self.assertStale("has no fingerprint line")
        (self.root / notices.NOTICES).unlink()
        self.assertStale("THIRD_PARTY_NOTICES is missing")
        self.generate()
        self.write(notices.FFI_INPUTS, FFI_INPUTS.replace("x86_64", "mips"))
        self.assertStale(
            "builds for mips, which third_party_notices.TARGETS doesn't name"
        )
        self.write(
            notices.FFI_INPUTS,
            FFI_INPUTS.replace("--locked", "--locked --features bindgen"),
        )
        self.assertStale(
            "runs cargo ndk's 'build -p tntmux-ffi --release --locked --features bindgen', and the "
            "notices model 'build -p tntmux-ffi --release --locked'"
        )
        self.write(
            notices.FFI_INPUTS,
            FFI_INPUTS.replace("abis=arm64-v8a x86_64", "abis="),
        )
        self.assertStale("names no ABIs")
        self.write(notices.FFI_INPUTS, FFI_INPUTS)
        self.write(audit.VERIFICATION, "<verification-metadata")
        self.assertStale("fix it, then")


class GenerateTest(Fixture):
    def test_patched_foreign_sources_keep_their_notices_and_patch_inputs_are_fingerprinted(
        self,
    ):
        _, entry = self.add_source_patch()
        key = (entry["package"], entry["version"])
        self.about["crates"].append(self.crate(*key, "MIT", source=None))
        self.about["licenses"][1]["used_by"].append(
            {"crate": {"name": key[0], "version": key[1]}}
        )
        self.tree.add(key)
        self.generate()
        self.assertIn("patched-library 1.0.0: MIT\n", self.text())
        self.assertEqual([], notices.check(self.root))
        (patch,) = patch_series.read(
            (self.root / "patches" / entry["series"]).parent
        )
        patch.write_text(patch.read_text() + "\n")
        self.assertTrue(notices.check(self.root))

    def test_the_notices_list_each_part_with_its_license(self):
        counts = self.generate()
        text = self.text()
        self.assertEqual(
            (1, 1, 1),
            (counts["crates"], counts["artifacts"], counts["NOTICE files"]),
        )
        self.assertIn(
            "serde 1.0.0: MIT OR Apache-2.0; used under Apache-2.0\n", text
        )
        self.assertNotIn(
            "ours 0.1.0", text
        )  # the workspace's own crates are TNTmux
        self.assertIn("Rust 1.99.0", text)
        self.assertIn("\nandroidx.core:core 1.0.0\n", text)
        self.assertIn(
            "androidx.core:core 1.0.0, classes.jar!META-INF/NOTICE.txt:\n\ncore's notice\n",
            text,
        )
        self.assertIn(
            f"termlib 0.3.14 (https://github.com/connectbot/termlib, commit {self.commit})",
            text,
        )
        self.assertIn(
            "0001-kotlin-fix.patch: lib/src/main/java/org/connectbot/terminal/Terminal.kt\n",
            text,
        )
        self.assertIn(
            "0002-native-scroll.patch: lib/src/main/cpp/libvterm/src/screen.c\n",
            text,
        )
        self.assertIn(LIBVTERM.strip(), text)
        # One Apache-2.0 text, termlib's, for the crate, the artifact, termlib and Rust's standard library; the MIT
        # text only the workspace's crate uses isn't given.
        self.assertEqual(
            1, text.count("License 1 of 1: Apache License 2.0 (Apache-2.0)")
        )
        self.assertIn(
            "For: androidx.core:core 1.0.0, Rust's standard library 1.99.0, serde 1.0.0, termlib 0.3.14",
            text,
        )
        self.assertNotIn("Someone", text)
        self.assertEqual([], notices.check(self.root))

    def test_copies_of_a_license_that_differ_only_in_spacing_are_given_once(
        self,
    ):
        respaced = APACHE_TEXT.replace("\n", "\r\n   ").replace(
            "TERMS", "TERMS "
        )
        other = APACHE_TEXT + "\nCopyright 2020 serde's authors\n"
        self.about["crates"] += [
            self.crate("libc", "0.2.0", "MIT OR Apache-2.0"),
            self.crate("log", "0.4.0", "Apache-2.0"),
        ]
        self.about["licenses"] += [
            license_entry(
                "Apache-2.0", "Apache License 2.0", respaced, ("libc", "0.2.0")
            ),
            license_entry(
                "Apache-2.0", "Apache License 2.0", other, ("log", "0.4.0")
            ),
        ]
        self.tree |= {("libc", "0.2.0"), ("log", "0.4.0")}
        self.generate()
        text = self.text()
        self.assertIn(
            "License 1 of 2: Apache License 2.0 (Apache-2.0)\nFor: androidx.core:core 1.0.0, libc 0.2.0, "
            "Rust's standard library 1.99.0, serde 1.0.0, termlib 0.3.14\n",
            text,
        )
        self.assertIn(
            "License 2 of 2: Apache License 2.0 (Apache-2.0)\nFor: log 0.4.0\n",
            text,
        )
        self.assertIn("Copyright 2020 serde's authors", text)
        self.assertNotIn("\r", text)

    def test_mpl_crates_say_where_their_source_is(self):
        self.about["crates"] += [
            self.crate("uniffi", "0.32.2", "MPL-2.0"),
            self.crate("uniffi_core", "0.32.2", "MPL-2.0"),
        ]
        self.about["licenses"].append(
            license_entry(
                "MPL-2.0",
                "Mozilla Public License 2.0",
                "MPL text",
                ("uniffi", "0.32.2"),
                ("uniffi_core", "0.32.2"),
            )
        )
        self.tree |= {("uniffi", "0.32.2"), ("uniffi_core", "0.32.2")}
        self.generate()
        text = self.text()
        self.assertIn(
            "https://crates.io/crates/uniffi_core/0.32.2\n"
            "https://github.com/mozilla/uniffi-rs/tree/v0.32.2\n",
            text,
        )
        self.assertIn(
            "For: uniffi 0.32.2, uniffi_core 0.32.2\n\nMPL text\n", text
        )

    def test_cargo_abouts_crates_must_be_cargo_trees(self):
        self.tree = {("serde", "1.0.0"), ("ours", "0.1.0"), ("tokio", "1.0.0")}
        self.assertFails("it adds [] and misses [('tokio', '1.0.0')]")

    def test_native_code_needs_its_notices(self):
        self.about["crates"].append(
            self.crate(
                "aws-lc-sys",
                "0.45.0",
                "Apache-2.0",
                build=("cc",),
                files={
                    "LICENSE": "AWS Libcrypto (AWS-LC)\r\nCopyright Amazon\n"
                },
            )
        )
        self.about["licenses"][0]["used_by"] += [
            {"crate": {"name": name, "version": version}}
            for name, version in (
                ("aws-lc-sys", "0.45.0"),
                ("libz-sys", "1.0.0"),
            )
        ]
        self.tree.add(("aws-lc-sys", "0.45.0"))
        self.generate()
        self.assertIn(
            "aws-lc-sys 0.45.0's LICENSE, for AWS-LC, the C code it bundles and builds:\n\n"
            "AWS Libcrypto (AWS-LC)\nCopyright Amazon\n",
            self.text(),
        )
        for build, links in ((("cmake",), None), ((), "z")):
            with self.subTest(build=build, links=links):
                self.about["crates"].append(
                    self.crate(
                        "libz-sys", "1.0.0", "MIT", build=build, links=links
                    )
                )
                self.tree.add(("libz-sys", "1.0.0"))
                self.assertFails(
                    "libz-sys 1.0.0 builds native code, which NATIVE doesn't name"
                )
                self.about["crates"].pop()

    def test_a_template_license_needs_the_crates_own_file(self):
        template = "ISC License:\n\nCopyright <year> <owner>\n\nPermission to use, copy, modify\n"
        self.about["crates"].append(self.crate("untrusted", "0.7.1", "ISC"))
        self.about["licenses"].append(
            license_entry(
                "ISC", "ISC License", template, ("untrusted", "0.7.1")
            )
        )
        self.tree.add(("untrusted", "0.7.1"))
        self.assertFails(
            "cargo-about has only the template of ISC for untrusted 0.7.1, with no copyright in it"
        )
        # aws-lc-rs's own file gives its copyright, so the template isn't given.
        self.about["crates"][-1] = self.crate(
            "aws-lc-rs",
            "1.18.1",
            "ISC AND (Apache-2.0 OR ISC)",
            files={"LICENSE": "ISC license\n\nCopyright Amazon.com, Inc.\n"},
        )
        self.about["licenses"][-1] = license_entry(
            "ISC", "ISC License", template, ("aws-lc-rs", "1.18.1")
        )
        self.tree = {
            ("ours", "0.1.0"),
            ("serde", "1.0.0"),
            ("aws-lc-rs", "1.18.1"),
        }
        self.generate()
        text = self.text()
        self.assertIn(
            "aws-lc-rs 1.18.1's LICENSE, for its ISC license, with its copyright:\n\nISC license\n\n"
            "Copyright Amazon.com, Inc.\n",
            text,
        )
        self.assertIn(
            "aws-lc-rs 1.18.1: ISC AND (Apache-2.0 OR ISC); used under ISC\n",
            text,
        )
        self.assertNotIn("<year>", text)

    def test_a_crates_notice_file_is_given(self):
        self.about["crates"][1] = self.crate(
            "serde",
            "1.0.0",
            "MIT OR Apache-2.0",
            files={"NOTICE": "serde's notice\n"},
        )
        self.generate()
        self.assertIn(
            "serde 1.0.0's NOTICE, for its NOTICE file:\n\nserde's notice\n",
            self.text(),
        )

    def test_what_an_artifact_packages_is_read_for_notices_and_native_code(
        self,
    ):
        # Every AAR the build pins for it, whatever module metadata named it; its classes.jar and libs/ jars, but
        # not another JAR inside, which the build doesn't package.
        other = archive(
            {
                "libs/extra.jar": archive(
                    {"META-INF/NOTICE": b"extra's notice\n"}
                ),
                "inspector.jar": archive(
                    {
                        "META-INF/NOTICE": b"inspector's notice\n",
                        "lib/x86_64/libinspect.so": b"\x7fELF",
                    }
                ),
            }
        )
        self.write(
            audit.VERIFICATION,
            (self.root / audit.VERIFICATION)
            .read_text()
            .replace(
                '<artifact name="core-1.0.0.module">',
                f'<artifact name="core.aar"><sha256 value="{sha256(other)}"/></artifact>\n'
                f'         <artifact name="core-1.0.0-sources.jar"><sha256 value="{"e" * 64}"/></artifact>\n'
                '         <artifact name="core-1.0.0.module">',
            ),
        )
        registry = audit_fixture.Registry(
            {
                f"{audit.REPOSITORIES[0]}/androidx/core/core/1.0.0/core-1.0.0.aar": (
                    other,
                    None,
                )
            }
        )
        self.generate(
            registry
        )  # the AAR's URL is name-version.aar, as the module's files say
        text = self.text()
        self.assertIn(
            "androidx.core:core 1.0.0, libs/extra.jar!META-INF/NOTICE:\n\nextra's notice\n",
            text,
        )
        self.assertIn("core's notice", text)
        self.assertNotIn("inspector's notice", text)
        self.pin_aar(archive({"jni/arm64-v8a/libcore.so": b"\x7fELF"}))
        self.cache_aar(archive({"jni/arm64-v8a/libcore.so": b"\x7fELF"}))
        self.edit_row(
            2,
            integrity_reference=sha256(
                archive({"jni/arm64-v8a/libcore.so": b"\x7fELF"})
            ),
        )
        self.assertFails(
            "androidx.core:core 1.0.0 ships jni/arm64-v8a/libcore.so, native code ANDROID_NATIVE "
            "doesn't name"
        )
        with mock.patch.dict(
            notices.ANDROID_NATIVE,
            {"androidx.core:core": ({"libother.so"}, "none")},
        ):
            self.assertFails(
                "ships jni/arm64-v8a/libcore.so, native code ANDROID_NATIVE doesn't name"
            )
        with mock.patch.dict(
            notices.ANDROID_NATIVE,
            {"androidx.core:core": ({"libcore.so"}, "none: its own code")},
        ):
            self.generate()

    def test_an_artifact_must_be_apache_or_a_reviewed_choice(self):
        self.edit_row(2, license_metadata="MIT")
        self.assertFails(
            "androidx.core:core 1.0.0 is MIT: the notices give only Apache-2.0 artifacts"
        )
        self.edit_row(2, license_metadata="MIT; Apache-2.0")
        self.assertFails("androidx.core:core 1.0.0 is MIT or Apache-2.0")
        with mock.patch.dict(
            audit.CHOICES, {"androidx.core:core": "Apache-2.0"}
        ):
            self.generate()
        self.assertIn(
            "\nandroidx.core:core 1.0.0: Apache-2.0 OR MIT; used under Apache-2.0\n",
            self.text(),
        )

    def test_jna_needs_libffis_notice_checked_for_its_version(self):
        lock = (
            audit_fixture.GRADLE_LOCK
            + "net.java.dev.jna:jna:5.20.0=releaseRuntimeClasspath\n"
        )
        self.write(audit.LOCKFILE, lock)
        self.write(
            audit.VERIFICATION,
            (self.root / audit.VERIFICATION)
            .read_text()
            .replace(
                "   </components>",
                '      <component group="net.java.dev.jna" name="jna" version="5.20.0">\n'
                f'         <artifact name="jna-5.20.0.pom"><sha256 value="{"f" * 64}"/></artifact>\n'
                "      </component>\n   </components>",
            ),
        )
        rows = self.rows() + [
            dict(
                self.rows()[2],
                package="net.java.dev.jna:jna",
                version="5.20.0",
                license_metadata="LGPL-2.1-or-later; Apache-2.0",
                integrity_reference="f" * 64,
                upstream_evidence=f"{audit.REPOSITORIES[1]}/"
                f"{audit.pom_path('net.java.dev.jna', 'jna', '5.20.0')}",
            )
        ]
        audit.write(self.root, rows)
        self.assertFails(
            f"JNA is 5.20.0, and libffi's notice was checked for {notices.LIBFFI['jna']}"
        )
        with mock.patch.dict(notices.LIBFFI, jna="5.20.0"):
            self.generate()
        self.assertIn(
            "net.java.dev.jna:jna 5.20.0: Apache-2.0 OR LGPL-2.1-or-later; used under Apache-2.0",
            self.text(),
        )
        self.assertIn(
            f"libffi, in JNA 5.20.0's native library ({notices.LIBFFI['source']}):\n\n{LIBFFI}",
            self.text(),
        )

    def test_an_artifact_comes_from_the_cache_or_the_repository_with_its_pinned_hash(
        self,
    ):
        url = f"{audit.REPOSITORIES[1]}/androidx/core/core/1.0.0/core-1.0.0.aar"
        self.cache_aar(b"a stale copy")
        registry = audit_fixture.Registry({url: (self.aar, None)})
        self.generate(registry)
        self.assertEqual(url, registry.asked[-1])
        self.assertIn("core's notice", self.text())
        (self.root / notices.NOTICES).unlink()
        self.assertFails(
            f"{url} doesn't have the SHA-256",
            audit_fixture.Registry({url: (b"tampered", None)}),
        )
        self.assertFails("core-1.0.0.aar is in neither Gradle's cache nor")
        # A file module metadata names otherwise is tried under its URL's name too, past one that doesn't match.
        self.pin_aar(self.aar)
        renamed = (
            (self.root / audit.VERIFICATION)
            .read_text()
            .replace('name="core-1.0.0.aar"', 'name="core.aar"')
        )
        self.write(audit.VERIFICATION, renamed)
        self.write(audit.LOCKFILE, audit_fixture.GRADLE_LOCK)
        rows = self.rows()
        rows[2]["integrity_reference"] = (
            audit_fixture.TOOL
        )  # the .module is its main file now
        audit.write(self.root, rows)
        base = f"{audit.REPOSITORIES[0]}/androidx/core/core/1.0.0"
        self.generate(
            audit_fixture.Registry(
                {
                    f"{base}/core.aar": (b"another file", None),
                    f"{base}/core-1.0.0.aar": (self.aar, None),
                }
            )
        )
        self.assertIn("core's notice", self.text())

    def test_the_audit_they_read_must_be_current(self):
        crate_row, termlib_row, artifact_row = self.rows()
        audit.write(self.root, [crate_row, termlib_row])
        self.assertFails(
            "the notices read the dependency audit, which isn't current: maven androidx.core:core 1.0.0 "
            "isn't in the audit"
        )
        audit.write(
            self.root,
            [
                crate_row,
                termlib_row,
                dict(artifact_row, published_utc="yesterday"),
            ],
        )
        self.assertFails("isn't a UTC timestamp")

    def test_every_crate_needs_a_license_text(self):
        self.about["licenses"][0]["used_by"] = []
        self.assertFails("cargo-about gave serde 1.0.0 no license text")

    def test_vendoring_record_matches_both_upstreams(self):
        path = self.root / notices.VENDOR
        original = json.loads(path.read_text())
        for component, revision, message in (
            ("termlib", "0" * 40, "match the termlib gitlink"),
            ("libvterm", "846", "match README.termlib"),
        ):
            vendor = {
                **original,
                component: {**original[component], "revision": revision},
            }
            path.write_text(json.dumps(vendor))
            with self.subTest(component=component):
                self.assertFails(message)
        path.write_text(json.dumps(original))

    def test_vendoring_record_matches_the_shipped_parsers_and_their_licenses(
        self,
    ):
        path = self.root / notices.VENDOR
        original = json.loads(path.read_text())
        for component, key, value in (
            ("termlib", "license", "MIT"),
            ("libvterm", "license", "Apache-2.0"),
            ("termlib", "shipped", False),
            ("libvterm", "security_critical", False),
            (
                "termlib",
                "cpe",
                original["libvterm"]["cpe"].replace("libvterm", "termlib"),
            ),
            ("libvterm", "cpe", None),
            (
                "libvterm",
                "cpe",
                original["libvterm"]["cpe"].replace("leonerd", "other"),
            ),
        ):
            with self.subTest(component=component, key=key, value=value):
                vendor = {
                    **original,
                    component: {**original[component], key: value},
                }
                path.write_text(json.dumps(vendor))
                self.assertFails(f"{component}.{key}")
        path.write_text(json.dumps(original))

    def test_a_change_to_libvterms_license_requires_review(self):
        self.termlib_repository(
            {notices.LIBVTERM: LIBVTERM + "Additional restriction\n"}
        )
        self.assertFails("libvterm's LICENSE")

    def test_termlib_must_be_apache_and_its_patches_applied(self):
        self.write(f"{notices.PATCHES}/stray.patch", KOTLIN_PATCH)
        self.assertFails("series omits stray.patch")
        (self.root / notices.PATCHES / "stray.patch").unlink()
        self.write(f"{notices.PATCHES}/series", SERIES + "0003-gone.patch\n")
        self.assertFails("missing or unsafe patch 0003-gone.patch")
        self.write(f"{notices.PATCHES}/series", SERIES)
        self.write(
            f"{notices.PATCHES}/0001-kotlin-fix.patch",
            "a description, but no diff\n",
        )
        self.assertFails("git apply --numstat")
        self.write(f"{notices.PATCHES}/0001-kotlin-fix.patch", KOTLIN_PATCH)
        self.commit = self.termlib_repository(
            {"LICENSE": "Some other license\n"}
        )
        self.assertFails(
            "LICENSE is no longer apache.org's Apache License 2.0 text"
        )

    def test_cargo_about_must_be_the_pinned_version(self):
        with mock.patch.object(
            notices, "run", return_value="cargo-about 0.9.2\n"
        ):
            with self.assertRaises(notices.NoticesError) as caught:
                notices.cargo_about(self.root, ["aarch64-linux-android"])
        self.assertIn(
            f"cargo-about 0.9.2 isn't cargo-about {notices.CARGO_ABOUT}: {notices.INSTALL}",
            str(caught.exception),
        )
        missing = notices.NoticesError(
            "cargo about --version: error: no such command: `about`"
        )
        with mock.patch.object(notices, "run", side_effect=missing):
            with self.assertRaises(notices.NoticesError) as caught:
                notices.cargo_about(self.root, ["aarch64-linux-android"])
        self.assertIn(
            f"install it with {notices.INSTALL}", str(caught.exception)
        )

    def test_cargo_abouts_configuration_is_deny_tomls_with_apache_first(self):
        self.write(
            "deny.toml",
            '[licenses]\nallow = ["MIT", "Apache-2.0", "ISC"]\n'
            'exceptions = [{ name = "uniffi", allow = ["MPL-2.0"] }]\n',
        )
        config = tomllib.loads(
            notices.about_config(self.root, ["aarch64-linux-android"])
        )
        self.assertEqual(
            {
                "accepted": ["Apache-2.0", "MIT", "ISC"],
                "targets": ["aarch64-linux-android"],
                "ignore-build-dependencies": True,
                "ignore-dev-dependencies": True,
                "uniffi": {"accepted": ["MPL-2.0"]},
            },
            config,
        )


class RepositoryTest(unittest.TestCase):
    def test_the_notices_are_current(self):
        self.assertEqual([], notices.check())


if __name__ == "__main__":
    unittest.main()
