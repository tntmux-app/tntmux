"""Source patches are reproducible, fail closed, and refresh through ordinary Git operations."""

import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

import source_patches as patches
import patch_series

OLD = 'pub const VALUE: &str = "old";\n'
NEW = '// TNTmux: use the new value.\npub const VALUE: &str = "new";\n'
MESSAGE = """[lib] Change the value

Description: Use the new value in the fixture.
Origin: vendor
Forwarded: no
Applied-Upstream: no
Last-Update: 2026-11-23"""


def tar_bytes(prefix, files, extra=()):
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w:gz") as archive:
        for name, (text, executable) in files.items():
            body = text.encode()
            info = tarfile.TarInfo(prefix + "/" + name)
            info.size = len(body)
            info.mode = 0o755 if executable else 0o644
            archive.addfile(info, io.BytesIO(body))
        for info in extra:
            archive.addfile(info)
    return data.getvalue()


def install(root, name="dependency", version="1.0.0", package=None, extra=None):
    package = package or name
    files = {
        "Cargo.toml": (
            f'[package]\nname = "{package}"\nversion = "{version}"\nlicense = "MIT"\n',
            False,
        ),
        "src/lib.rs": (OLD, False),
        "tool.sh": ("#!/bin/sh\nexit 0\n", True),
        **(extra or {}),
    }
    body = tar_bytes(f"{package}-{version}", files)
    cache = root / "archives"
    cache.mkdir(exist_ok=True)
    digest = patches.sha256(body)
    (cache / digest).write_bytes(body)
    expected = root / f"expected-{name}-{version}"
    for filename, (text, executable) in dict(
        files, **{"src/lib.rs": (NEW, False)}
    ).items():
        path = expected / filename
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        path.chmod(0o755 if executable else 0o644)
    series = root / "patches" / name
    with tempfile.TemporaryDirectory(dir=root) as scratch:
        repo = Path(scratch)
        patches.unpack(
            cache / digest, {"strip_prefix": f"{package}-{version}"}, repo
        )
        (repo / "src/lib.rs").write_text(NEW)
        patches.git(repo, "commit", "-qam", MESSAGE)
        patch_series.export(repo, "upstream", series)
    manifest = root / patches.MANIFEST
    entries = json.loads(manifest.read_text()) if manifest.exists() else {}
    entry = dict(
        package=package,
        version=version,
        url=f"https://static.crates.io/crates/{package}/{package}-{version}.crate",
        sha256=digest,
        strip_prefix=f"{package}-{version}",
        series=f"{name}/series",
        result_sha256=patches.tree_hash(expected),
    )
    entries[name] = entry
    manifest.write_text(json.dumps(entries))
    return entry


class SourcePatchesTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.entry = install(self.root)
        self.cache = self.root / "archives"
        self.output = patches.output(self.root, "dependency", self.entry)

    def save(self, entry):
        (self.root / patches.MANIFEST).write_text(
            json.dumps({"dependency": entry})
        )

    def snapshot(self, name="dependency", entry=None):
        entry = entry or self.entry
        destination = patches.output(self.root, name, entry)
        destination.parent.mkdir(parents=True, exist_ok=True)
        patches.snapshot(self.root, entry, destination, self.cache)
        return destination

    def test_source_bootstraps_a_new_patch_from_only_verified_archive_fields(
        self,
    ):
        script = self.root / "scripts/ci/source_patches.py"
        script.parent.mkdir(parents=True)
        script.write_bytes(Path(patches.__file__).read_bytes())
        (script.parent / "patch_series.py").write_bytes(
            Path(patch_series.__file__).read_bytes()
        )
        cache = self.root / "tntmux/source-archives"
        cache.parent.mkdir()
        self.cache.rename(cache)
        environment = dict(os.environ, XDG_CACHE_HOME=str(self.root))

        def run(*args):
            return subprocess.run(
                [sys.executable, script, *args],
                capture_output=True,
                text=True,
                env=environment,
                timeout=10,
            )

        draft = {
            key: value
            for key, value in self.entry.items()
            if key not in {"series", "result_sha256"}
        }
        self.save(draft)
        source = self.root / "upstream"
        opened = run("source", "dependency", source)
        self.assertEqual(0, opened.returncode, opened.stderr)
        self.assertEqual(OLD, (source / "src/lib.rs").read_text())
        self.assertEqual(
            "upstream",
            patches.git(source, "describe", "--tags", "--exact-match").strip(),
        )
        for args in (
            ("check",),
            ("verify",),
            ("snapshot", "dependency", self.root / "snapshot"),
        ):
            with self.subTest(args=args):
                self.assertNotEqual(0, run(*args).returncode)
        (cache / draft["sha256"]).write_bytes(b"changed")
        retry = self.root / "retry"
        self.assertIn(
            "does not match its SHA-256",
            run("source", "dependency", retry).stderr,
        )
        self.assertFalse(retry.exists())

    def test_snapshot_applies_a_standard_diff_and_preserves_archive_and_executable_modes(
        self,
    ):
        original = (self.cache / self.entry["sha256"]).read_bytes()
        self.snapshot()
        self.assertEqual(NEW, (self.output / "src/lib.rs").read_text())
        self.assertFalse((self.output / ".git").exists())
        self.assertTrue((self.output / "tool.sh").stat().st_mode & 0o111)
        self.assertEqual(
            original, (self.cache / self.entry["sha256"]).read_bytes()
        )
        with mock.patch.object(
            patches, "archive", side_effect=AssertionError("check is offline")
        ):
            patches.check(self.root)
        patches.verify(self.root, self.cache)

    def test_the_same_code_reconstructs_unrelated_packages_and_multiple_versions(
        self,
    ):
        install(self.root, "second", "2.0.0")
        install(self.root, "older", "0.9.0", package="dependency")
        for name, entry in patches.records(self.root).items():
            self.assertEqual(
                NEW, (self.snapshot(name, entry) / "src/lib.rs").read_text()
            )
        patches.verify(self.root, self.cache)

    def test_a_snapshot_left_over_after_an_upgrade_fails_both_checks(self):
        self.snapshot()
        older = self.output.with_name("dependency-0.9.0")
        older.mkdir()
        (older / "Cargo.toml").write_text('[package]\nname = "dependency"\n')
        for check, args in (
            (patches.check, (self.root,)),
            (patches.verify, (self.root, self.cache)),
        ):
            with (
                self.subTest(check=check.__name__),
                self.assertRaisesRegex(patches.PatchError, older.name),
            ):
                check(*args)

    def test_export_leaves_an_existing_unowned_patch_alone_and_checks_series_bytes(
        self,
    ):
        with tempfile.TemporaryDirectory() as work:
            repo = Path(work)
            patches.apply_patches(self.root, self.entry, repo, self.cache)
            directory = patches.series_dir(self.root, self.entry)
            order = directory / "series"
            old = order.read_bytes()
            order.write_bytes(old.replace(b"\n", b"\r\n"))
            with self.assertRaisesRegex(
                patches.PatchError, "changes the queue"
            ):
                patch_series.export(repo, "upstream", directory, check=True)
            order.unlink()
            (patch,) = directory.glob("*.patch")
            patch.write_text("local work\n")
            with self.assertRaisesRegex(
                patches.PatchError, "without an owning series"
            ):
                patch_series.export(repo, "upstream", directory)
            self.assertEqual("local work\n", patch.read_text())

    def test_failed_series_write_leaves_the_old_queue_ready_to_retry(self):
        repo = self.root / "refresh"
        repo.mkdir()
        patches.apply_patches(self.root, self.entry, repo, self.cache)
        directory = patches.series_dir(self.root, self.entry)
        before = {p.name: p.read_bytes() for p in directory.iterdir()}
        patches.git(
            repo,
            "commit",
            "--amend",
            "-qm",
            MESSAGE.replace("Change the value", "Rename the change"),
        )
        write = Path.write_bytes

        def full(path, data):
            if path.name == "series":
                raise OSError("disk full")
            return write(path, data)

        with (
            mock.patch.object(Path, "write_bytes", full),
            self.assertRaisesRegex(OSError, "disk full"),
        ):
            patch_series.export(repo, "upstream", directory)
        self.assertEqual(
            before, {p.name: p.read_bytes() for p in directory.iterdir()}
        )
        patch_series.export(repo, "upstream", directory)
        patch_series.export(repo, "upstream", directory, check=True)

    def test_export_preserves_queue_during_an_unfinished_rebase(self):
        repo = self.root / "refresh"
        repo.mkdir()
        patches.apply_patches(self.root, self.entry, repo, self.cache)
        patches.git(repo, "checkout", "-qb", "release", "upstream")
        (repo / "src/lib.rs").write_text("upstream changed the same line\n")
        patches.git(repo, "commit", "-qam", "Advance the release")
        patches.git(repo, "checkout", "patched")
        with self.assertRaises(patches.PatchError):
            patches.git(repo, "rebase", "release")
        directory = patches.series_dir(self.root, self.entry)
        before = {p.name: p.read_bytes() for p in directory.iterdir()}
        with self.assertRaisesRegex(patches.PatchError, "finish the rebase"):
            patch_series.export(repo, "release", directory)
        self.assertEqual(
            before, {p.name: p.read_bytes() for p in directory.iterdir()}
        )

    def test_windows_source_retains_crlf_through_a_mail_round_trip(self):
        repo = self.root / "windows"
        repo.mkdir()
        patches.git(repo, "init", "-q")
        (repo / ".gitattributes").write_text(
            "*.cmd -text whitespace=cr-at-eol\n"
        )
        source = repo / "build.cmd"
        source.write_bytes(b"echo old\r\n")
        patches.git(repo, "add", ".")
        patches.git(repo, "commit", "-qm", "Upstream")
        patches.git(repo, "tag", "upstream")
        changed = b"REM TNTmux: use the new value.\r\necho new\r\n"
        source.write_bytes(changed)
        patches.git(repo, "commit", "-qam", MESSAGE)
        directory = self.root / "windows-queue"
        patch_series.export(repo, "upstream", directory)
        patches.git(repo, "checkout", "--detach", "upstream")
        patch_series.apply(repo, directory)
        self.assertEqual(changed, source.read_bytes())
        patch_series.export(repo, "upstream", directory, check=True)

    def test_export_uses_the_queue_author_for_a_contributors_commit(self):
        repo = self.root / "refresh"
        repo.mkdir()
        patches.apply_patches(self.root, self.entry, repo, self.cache)
        upstream = "Signed-off-by: Upstream Developer <upstream@example.org>"
        directory = patches.series_dir(self.root, self.entry)
        patches.git(repo, "config", "format.from", "true")
        patches.git(repo, "config", "format.forceInBodyFrom", "true")
        patches.git(repo, "config", "author.name", "Contributrice René")
        patches.git(repo, "config", "author.email", "person@example.org")
        for edit in (
            ["--reset-author"],
            ["--author=TNTmux patch queue <patches@tntmux.invalid>"],
        ):
            with self.subTest(edit=edit):
                subprocess.run(
                    [
                        "git",
                        "-C",
                        repo,
                        "-c",
                        "user.name=Contributrice René",
                        "-c",
                        "user.email=person@example.org",
                        "-c",
                        "commit.gpgsign=false",
                        "commit",
                        "--amend",
                        "-s",
                        *edit,
                        "-qm",
                        MESSAGE + "\n\n" + upstream,
                    ],
                    check=True,
                    timeout=10,
                )
                patch_series.export(repo, "upstream", directory)
                (mail,) = patch_series.read(directory)
                text = mail.read_text()
                self.assertEqual(
                    ["From: TNTmux patch queue <patches@tntmux.invalid>"],
                    [
                        line
                        for line in text.splitlines()
                        if line.startswith("From: ")
                    ],
                )
                self.assertNotIn("person@example.org", text)
                self.assertIn(upstream, text)
                patches.git(repo, "checkout", "--detach", "upstream")
                patch_series.apply(repo, directory)
                self.assertEqual(
                    "TNTmux patch queue <patches@tntmux.invalid>",
                    patches.git(
                        repo, "show", "-s", "--format=%an <%ae>"
                    ).strip(),
                )
                patch_series.export(repo, "upstream", directory, check=True)

    def test_series_must_list_each_patch_exactly_once(self):
        directory = patches.series_dir(self.root, self.entry)
        (path,) = patch_series.read(directory)
        for order, message in [
            ("", "omits"),
            ((path.name + "\n") * 2, "twice"),
            ("0001-missing.patch\n", "missing"),
        ]:
            (directory / "series").write_text(order)
            with (
                self.subTest(order=order),
                self.assertRaisesRegex(patches.PatchError, message),
            ):
                patches.records(self.root)

    def test_each_patch_needs_its_message_fields_and_each_hunk_its_marker(self):
        (patch,) = patch_series.read(patches.series_dir(self.root, self.entry))
        mail = patch.read_text()
        for old, new, problem in [
            ("Origin: vendor", "", "Origin"),
            ("Forwarded: no", "Forwarded: maybe", "Forwarded"),
            ("Last-Update: 2026", "Last-Update: soon", "Last-Update"),
            ("+// TNTmux:", "+// tntmux:", "TNTmux:"),
            ("+// TNTmux:", "+//", "TNTmux:"),
        ]:
            with (
                self.subTest(replacement=new),
                self.assertRaisesRegex(patches.PatchError, problem),
            ):
                patch_series.validate(patch.name, mail.replace(old, new))
        with self.assertRaisesRegex(patches.PatchError, "TNTmux:"):
            patch_series.validate(
                patch.name, mail + "@@ -10 +10 @@\n-old\n+new\n"
            )

    def test_cache_corruption_is_rejected_before_extraction(self):
        (self.cache / self.entry["sha256"]).write_bytes(b"corrupt")
        with mock.patch.object(
            patches, "unpack", side_effect=AssertionError("must verify first")
        ):
            with self.assertRaisesRegex(patches.PatchError, "archive.*SHA-256"):
                self.snapshot()
        self.assertFalse(self.output.exists())

    def test_redirects_and_wrong_download_hashes_are_rejected(self):
        body = (self.cache / self.entry["sha256"]).read_bytes()
        for status, downloaded in (("302", body), ("200", b"wrong")):
            with (
                self.subTest(status=status),
                tempfile.TemporaryDirectory() as cache,
            ):

                def curl(command, **kwargs):
                    Path(command[command.index("--output") + 1]).write_bytes(
                        downloaded
                    )
                    return subprocess.CompletedProcess(command, 0, status, "")

                with mock.patch.object(
                    patches.subprocess, "run", side_effect=curl
                ):
                    with self.assertRaises(patches.PatchError):
                        patches.archive(self.entry, Path(cache))

    def test_bad_patch_or_result_hash_never_produces_a_snapshot(self):
        (patch,) = patch_series.read(patches.series_dir(self.root, self.entry))
        original = patch.read_text()
        patch.write_text(original.replace('"old"', '"absent"'))
        with self.assertRaisesRegex(patches.PatchError, "git am"):
            self.snapshot()
        self.assertFalse(self.output.exists())
        patch.write_text(original)
        with self.assertRaisesRegex(patches.PatchError, "result_sha256"):
            self.snapshot(entry=dict(self.entry, result_sha256="0" * 64))
        self.assertFalse(self.output.exists())

    def test_changed_sources_and_modes_fail_check_and_snapshot_keeps_edits(
        self,
    ):
        self.snapshot()
        source = self.output / "src/lib.rs"
        source.write_text("my edit\n")
        with self.assertRaisesRegex(
            patches.PatchError, "committed snapshot differs"
        ):
            patches.check(self.root)
        with self.assertRaisesRegex(patches.PatchError, "already exists"):
            self.snapshot()
        self.assertEqual("my edit\n", source.read_text())
        source.write_text(NEW)
        (self.output / "tool.sh").chmod(0o644)
        with self.assertRaises(patches.PatchError):
            patches.check(self.root)

    def test_verification_rejects_a_patch_that_no_longer_matches_the_snapshot(
        self,
    ):
        self.snapshot()
        (patch,) = patch_series.read(patches.series_dir(self.root, self.entry))
        original = patch.read_text()
        patch.write_text(original.replace('"new"', '"different"'))
        with self.assertRaisesRegex(
            patches.PatchError, "patched upstream differs"
        ):
            patches.verify(self.root, self.cache)

    def test_archives_cannot_escape_or_supply_links_or_git_metadata(self):
        for name, kind in (
            ("../escape", tarfile.REGTYPE),
            ("dependency-1.0.0/link", tarfile.SYMTYPE),
            ("dependency-1.0.0/.git/config", tarfile.REGTYPE),
        ):
            with self.subTest(name=name):
                info = tarfile.TarInfo(name)
                info.type = kind
                info.linkname = "../../escape"
                body = tar_bytes("dependency-1.0.0", {}, [info])
                digest = patches.sha256(body)
                (self.cache / digest).write_bytes(body)
                self.save(dict(self.entry, sha256=digest))
                with self.assertRaises(patches.PatchError):
                    self.snapshot(entry=dict(self.entry, sha256=digest))
                self.assertFalse((self.root / "escape").exists())
                self.assertFalse(self.output.exists())

    def test_manifest_requires_pins_https_and_contained_patch_paths(self):
        for change in (
            {"sha256": "floating"},
            {"url": "http://example.test/source"},
            {"series": "../../escape/series"},
            {"strip_prefix": "../outside"},
        ):
            self.save(dict(self.entry, **change))
            with (
                self.subTest(change=change),
                self.assertRaises(patches.PatchError),
            ):
                patches.records(self.root)

    def test_a_new_upstream_is_merged_with_standard_git_rebase_and_format_patch(
        self,
    ):
        refreshed = self.root / "refresh"
        refreshed.mkdir()
        patches.apply_patches(self.root, self.entry, refreshed, self.cache)
        newer = install(
            self.root,
            version="1.1.0",
            extra={"UPSTREAM": ("new release\n", False)},
        )
        upstream = self.root / "upstream-next"
        upstream.mkdir()
        patches.unpack(self.cache / newer["sha256"], newer, upstream)
        patches.git(
            refreshed,
            "fetch",
            "--quiet",
            "--no-tags",
            upstream,
            "refs/tags/upstream:refs/remotes/next/upstream",
        )
        patches.git(refreshed, "rebase", "--onto", "next/upstream", "upstream")
        self.assertEqual(newer["result_sha256"], patches.tree_hash(refreshed))
        diff = patches.git(
            refreshed,
            "format-patch",
            "--stdout",
            "--full-index",
            "next/upstream",
        )
        self.assertIn("diff --git a/src/lib.rs b/src/lib.rs", diff)


if __name__ == "__main__":
    unittest.main()
