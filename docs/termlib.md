# termlib

TNTmux's terminal emulator and view come from
[connectbot/termlib](https://github.com/connectbot/termlib), on libvterm, at the
commit that [toolchain pins](toolchain-pins.md#source-integrated-submodules)
gives. This doc covers the upstream behavior TNTmux depends on, the patches
TNTmux keeps on termlib, and how to upgrade it. The
[vetting record](dependency-vetting.md#termlib) holds each upgrade's review.

## Upstream behavior TNTmux depends on

libvterm's `premove` callback pushes scrollback lines before the screen delivers
a pending scroll. It pushes a region's lines whenever a scroll empties the
region from the top, in either direction, or a sideways shift by the full width
empties rows that start at the top-left. TNTmux pushes those lines only for
upward scrolls and only after delivery. The Kotlin link tracker relies on that
order. A scroll up by the region's height or more sends its lines to history, as
a shorter one does.

- **`close()`** releases an emulator's state and throws on any later use. The
  app closes an emulator only after it stops writing to it and the view lets it
  go. Tests read the closed state through `isClosedForTesting`.
- **Accessibility** reads a command's input without its "Command:" label
  (`Prompt: $  ls`), since OSC 133's B marks only where the input starts and the
  overlay skips empty segments. TNTmux keeps upstream's reading rather than
  patch it.
- **SLF4J:** upstream routes four diagnostics through SLF4J
  (`org.slf4j:slf4j-api`), three of them in inline-image code that the app never
  enables. Rather than add a dependency,
  `android/termlib/src/main/kotlin/org/slf4j/LoggerFactory.kt` stands in for the
  two names upstream calls, and writes to Android's log. An upstream call beyond
  those two fails the build at its upgrade.
- **Compose:** the build leaves out upstream's Compose UI, the three files
  listed in [kotlin-excludes](../android/termlib/patches/kotlin-excludes), and
  no patch touches them. `TerminalSelectionGeometry.kt`, in termlib's main code,
  and `TerminalCanvasReference.kt`, in its tests, hold TNTmux's copies of that
  UI's selection geometry and row painter, derived from upstream's Apache-2.0
  code. The painter is the GL renderer's pixel reference. Both keep upstream's
  package, `org.connectbot.terminal`, as the SLF4J stand-in keeps `org.slf4j`.

## The patches

The [series](../android/termlib/patches/series) lists Kotlin, C++, and libvterm
patches in the order they apply. Each patch's description names its hooks,
fixes, or performance changes, and what upstream could adopt. Performance
patches also name the environment used to check them. The
[dependency patch guide](dependency-patches.md#patch-format) describes the
format for all vendored dependencies.

The [vendoring record](../third_party/termlib.metadata.json) identifies both
shipped components. The submodule gitlink pins termlib. Its copy of libvterm
records the upstream revision in `lib/src/main/cpp/libvterm/README.termlib`. The
libvterm CPE matches the product across revisions. The NVD dictionary has no
termlib entry. Check the
[CPE dictionary](https://nvd.nist.gov/products/cpe/search) when refreshing this
record.

## Upgrading termlib

Upgrade termlib monthly, or sooner for a fix TNTmux needs.
`scripts/android/termlib-queue.py` keeps the patches as commits, so an upgrade
is a rebase with three-way merges:

1. Fetch upstream into `third_party/termlib`, and pick a release commit that
   upstream published at least 3 days ago.
2. Run `import OLD` and `import DIR`, then `rebase DIR <full commit id>`.
   Resolve any conflict in `DIR`, and run `git -C DIR rebase --continue`.
3. Check each patch against what upstream fixed, even one that merged cleanly:
   shrink or drop what upstream does itself. Use interactive rebase to edit or
   drop commits in the patch-queue branch.
4. Run `scripts/android/libvterm-compare.py OLD DIR`. It compares the two
   libvterms, with their patches applied: the screens and scrollback that seeded
   writes leave, and the callbacks of named cases. It also runs the first seeds
   under ASan and UBSan (`--sanitized`), and fails when `DIR` crashes or hangs.
   Each difference it reports needs a cause in upstream's changes, or a patch.
5. Run `export DIR --pin`, which rewrites `android/termlib/patches/` and moves
   the submodule. Stage the new gitlink, and update the vendoring record, the
   [pin](toolchain-pins.md#source-integrated-submodules), and its
   [review](dependency-vetting.md#termlib). Refresh the dependency audit and the
   notices, and review the upstream and exported diffs.

`rebase --measure` counts each patch's conflicting regions, to compare patch
sets over the same upstream change.
