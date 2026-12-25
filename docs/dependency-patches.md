# Dependency source patches

Termlib and patched Rust crates use the same patch format and Git importer. For
the termlib submodule, see the
[queue and upgrade commands](termlib.md#upgrading-termlib).

Cargo builds directly from the checkout. For a dependency fix that can't come
from a compatible upstream release, Cargo selects a committed snapshot under
`third_party/crates/` through its standard
[`[patch.crates-io]`](https://doc.rust-lang.org/cargo/reference/overriding-dependencies.html#the-patch-section)
override. The snapshot stays outside the workspace and retains upstream's
license files and notices. The Git diffs in `patches/` are the source of truth
for changes to it.

`patches/manifest.json` gives each patch set an identifier, the original package
and version, the exact HTTPS archive and SHA-256, the archive prefix, the path
to its ordered `series` file, and the hash of the resulting files and executable
bits. The dependency audit checks the Cargo override and keeps the upstream
audit row for the patched package.

The repository policy check verifies the committed snapshot offline. Full
acceptance and changes to the patch or snapshot also reconstruct it from the
verified upstream archive and check that the bytes match. To run these checks,
use:

```sh
python3 scripts/ci/source_patches.py check
python3 scripts/ci/source_patches.py verify
```

## Patch format

Give each change a Git commit with a short descriptive subject. In its message,
include these [DEP-3 fields](https://dep-team.pages.debian.net/deps/dep3/).

| Field              | What to record                                                           |
| ------------------ | ------------------------------------------------------------------------ |
| `Description`      | What the patch changes and why.                                          |
| `Origin`           | The upstream commit for a backport, or `vendor` for TNTmux's own change. |
| `Forwarded`        | The upstream submission URL, `no`, or `not-needed`.                      |
| `Applied-Upstream` | The upstream version or commit that includes the change, or `no`.        |
| `Last-Update`      | The date you last edited the patch, in YYYY-MM-DD format.                |

Mark each changed hunk with a `TNTmux:` comment in the source language. Export
writes one numbered mail patch per commit with the author `TNTmux patch queue
<patches@tntmux.invalid>` and lists its filename in `series`. Sign off the
repository commit that changes the series. Export omits the scratch author's and
committer's sign-offs and keeps other upstream credits in the patch.

Apply the patches from the dependency's root with `git am`. Verification imports
the series and checks that exporting it reproduces every byte.

## Refresh a patch

1. Check the [dependency rules](practices/dependencies.md) and vet the new
   release. Before changing the recipe, unpack the old pinned source in a
   scratch Git repository and apply the current diffs:

   ```sh
   python3 scripts/ci/source_patches.py source askama_derive /tmp/patch-refresh
   python3 scripts/ci/patch_series.py import /tmp/patch-refresh patches/askama_derive
   ```

2. Update the recipe's package version, archive URL, SHA-256, and prefix. Unpack
   the new release and rebase the patch commits onto it:

   ```sh
   python3 scripts/ci/source_patches.py source askama_derive /tmp/upstream-next
   git -C /tmp/patch-refresh fetch --no-tags /tmp/upstream-next refs/tags/upstream:refs/remotes/next/upstream
   git -C /tmp/patch-refresh rebase --onto next/upstream upstream
   ```

3. Resolve conflicts and check which changes upstream already covers. Export the
   remaining commits and their series with `python3 scripts/ci/patch_series.py
   export /tmp/patch-refresh patches/askama_derive --base next/upstream`. Set
   `result_sha256` to the value from `python3 scripts/ci/source_patches.py hash
   /tmp/patch-refresh`.
4. Run `python3 scripts/ci/source_patches.py snapshot askama_derive
   /tmp/patched-crate`. Move the checked result into
   `third_party/crates/IDENTIFIER-VERSION`, replacing the superseded snapshot,
   and point Cargo's override at it.
5. Update `Cargo.lock`, the dependency audit, and the license notices with their
   usual generators. Run the focused tests, `cargo deny --locked check`, and
   `scripts/dev/check.py`.

## Add a patch

1. In `patches/manifest.json`, add an identifier with `package`, `version`,
   `url`, `sha256`, and `strip_prefix`. Use the vetted upstream archive.
2. Run `python3 scripts/ci/source_patches.py source IDENTIFIER /tmp/patch-new`.
   This verifies the archive and tags its contents as `upstream` in the scratch
   repository. Make and commit your fix there.
3. Run `python3 scripts/ci/patch_series.py export /tmp/patch-new
   patches/IDENTIFIER` and set the recipe's `series` to `IDENTIFIER/series`. Set
   `result_sha256` to the output of `python3 scripts/ci/source_patches.py hash
   /tmp/patch-new`. Follow steps 4 and 5 of [Refresh a patch](#refresh-a-patch)
   to install and verify the snapshot.

When a compatible release includes the change, remove the patch recipe, its
diffs, the snapshot, and the Cargo override.
