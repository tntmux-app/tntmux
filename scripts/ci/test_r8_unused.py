"""scripts/ci/r8_unused.py: which of R8's entries it keeps, and how it checks them against the baseline."""

import contextlib
import io
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import r8_unused

LINUX_X86_64 = platform.system() == "Linux" and platform.machine() == "x86_64"

USAGE = """\
com.tntmux.core.model.HostKey:
    public final java.lang.String getAddress()
    public final com.tntmux.core.model.HostKey copy(java.lang.String,int)
    public static synthetic com.tntmux.core.model.HostKey copy$default(com.tntmux.core.model.HostKey,java.lang.String,int,int,java.lang.Object)
    public final long component1-s-VKNKU()
    public final long getPaneId-s-VKNKU()
    public void <init>()
    public void <init>(java.lang.String,int,int,kotlin.jvm.internal.DefaultConstructorMarker)
    public void <init>(java.lang.String)
    public static final int $stable
    public static final com.tntmux.core.model.HostKey$Companion Companion
    private static final int MAX_PORT
    private final java.lang.Object guarded(kotlin.jvm.functions.Function0)
    public static final java.lang.Object getCore$delegate(com.tntmux.core.model.HostKey)
    public final java.lang.String visibleTextForTesting()
com.tntmux.core.model.Kind:
    public static kotlin.enums.EnumEntries getEntries()
    public static com.tntmux.core.model.Kind[] values()
com.tntmux.core.model.Program:
    public final java.lang.String copy(com.tntmux.core.model.Rows)
com.tntmux.core.model.Latch:
    public final int getBits()
    public final boolean active(int)
    public static final boolean active-impl(int,int)
    public static final int toggled-AbCdEfG(int,int)
com.tntmux.core.model.Route:
    public void <init>(java.lang.String)
com.tntmux.core.model.Boost:
    public static final void markInteraction()
com.tntmux.core.model.Boost$Companion:
    public final void markInteraction()
com.tntmux.core.model.Other:
    private final java.lang.Object guarded(kotlin.jvm.functions.Function0)
    private final java.util.List values
com.tntmux.core.model.TileRenderer$Slot:
    int background
com.tntmux.terminal.gl.GlyphConfig$Companion
com.tntmux.terminal.gl.GlyphConfig
com.tntmux.terminal.gl.GlyphConfig$Builder:
    public final void reset()
com.tntmux.core.model.HostKey$open$1
com.tntmux.core.model.HostKey$1
com.tntmux.core.model.ComposableSingletons$HostKeyKt
com.tntmux.core.model.R$string
com.tntmux.core.model.KeyTimingKt
com.tntmux.core.model.TestAccessKt
com.tntmux.ffi.SessionIdentity
com.tntmux.ffi.Bindings:
    public final void unusedCall()
org.connectbot.terminal.Terminal:
    public final void unusedUpstream()
"""
SOURCES = r8_unused.Sources(
    inline={("com.tntmux.core.model", "HostKey", "guarded")},
    bridges={("com.tntmux.core.model", "Boost", "markInteraction")},
    empty={"com.tntmux.core.model.KeyTimingKt"},
    value_classes={("com.tntmux.core.model", "Latch")},
    serializable={("com.tntmux.core.model", "Route")},
)
KEPT = {
    "com.tntmux.core.model.HostKey#getAddress()",
    "com.tntmux.core.model.HostKey#getPaneId-s-VKNKU()",
    "com.tntmux.core.model.HostKey#<init>(java.lang.String)",
    "com.tntmux.core.model.TileRenderer$Slot#background",
    "com.tntmux.terminal.gl.GlyphConfig",
    "com.tntmux.core.model.TestAccessKt",
    # A copy that returns something else is one a developer wrote.
    "com.tntmux.core.model.Program#copy(com.tntmux.core.model.Rows)",
    # A value class's code is in its static functions.
    "com.tntmux.core.model.Latch#active-impl(int,int)",
    "com.tntmux.core.model.Latch#toggled-AbCdEfG(int,int)",
    # The companion's own method, and an inline function's name in another class, are code a developer wrote.
    "com.tntmux.core.model.Boost$Companion#markInteraction()",
    "com.tntmux.core.model.Other#guarded(kotlin.jvm.functions.Function0)",
    "com.tntmux.core.model.Other#values",
}


# Test hooks, which kotlin-test-hook covers in R8's forms: an internal member's $module suffix, a getter, a setter, a
# value-class mangling with and without the suffix, a hook's local function, a class, a member of one, and a class
# inside one. A property named testing, and a hook local to another function, which the rule leaves alone, stay.
HOOKS = """\
com.tntmux.feature.desktop.DesktopView:
    public final java.util.List layoutForTesting$desktop()
    public final int getVotedForTesting$termlib()
    public final void setOnLaidOutForTesting$desktop(kotlin.jvm.functions.Function1)
    public final long cursorForTesting-AbCdEfG()
    public final long rowForTesting-3X2DG0k$desktop()
    private static final void layoutForTesting$helper(int)
    public final boolean getTesting()
    public final void setTesting(boolean)
    private static final void draw$helperForTesting(int)
    public final void draw()
com.tntmux.terminal.gl.TerminalGlChromeForTesting
com.tntmux.terminal.gl.TerminalKeyTesting:
    public final void setLookup(kotlin.jvm.functions.Function2)
com.tntmux.terminal.gl.TerminalKeyTesting$Lookup
"""


def git(root, *args):
    subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args],
        cwd=root,
        check=True,
        capture_output=True,
    )


class UnusedTest(unittest.TestCase):
    def test_keeps_the_apps_own_declarations_and_leaves_out_what_the_compiler_makes(
        self,
    ):
        self.assertEqual(KEPT, r8_unused.unused(USAGE, SOURCES))

    def test_leaves_test_hooks_to_their_ast_grep_rule(self):
        self.assertEqual(
            {
                "com.tntmux.feature.desktop.DesktopView#getTesting()",
                "com.tntmux.feature.desktop.DesktopView#setTesting(boolean)",
                "com.tntmux.feature.desktop.DesktopView#draw$helperForTesting(int)",
                "com.tntmux.feature.desktop.DesktopView#draw()",
            },
            r8_unused.unused(HOOKS, SOURCES),
        )

    @unittest.skipUnless(LINUX_X86_64, "ast-grep is pinned for Linux x86-64")
    def test_sources_name_what_compiles_to_code_nothing_calls(self):
        pinned = subprocess.run(
            [
                "bash",
                "-c",
                'eval "$(scripts/toolchain/install.py --env ast-grep 2>/dev/null)" && printf %s "$PATH"',
            ],
            cwd=r8_unused.ROOT,
            check=True,
            capture_output=True,
            text=True,
        ).stdout
        with (
            tempfile.TemporaryDirectory() as scratch,
            patch.dict(os.environ, {"PATH": pinned}),
        ):
            root = Path(scratch)
            folder = (
                root
                / "android/core/model/src/main/kotlin/com/tntmux/core/model"
            )
            folder.mkdir(parents=True)
            (folder / "KeyTiming.kt").write_text(
                "package com.tntmux.core.model\n\nconst val KEY_HOLD_MILLIS = 400L\nprivate const val B = 1\n"
                "internal inline fun <T : Comparable<T>> timed(block: () -> T): T {\n    val start = 1\n"
                "    return block()\n}\n"
                "inline fun Map<String, Int>.total(): Int = values.sum()\n"
                "inline fun <T> ((T) -> Unit).each(item: T) = this(item)\n"
            )
            (folder / "HostKey.kt").write_text(
                "package com.tntmux.core.model\n\nprivate const val MAX_PORT = 65535\n\n"
                'class HostKey {\n    private val shader = """\nvoid main() {}\n"""\n\n'
                "    private suspend inline fun <T> guarded(\n        block: () -> T,\n    ): T = "
                'block()\n\n    companion object {\n        private val glsl = """\nvoid f() {}\n"""\n\n'
                "        @JvmStatic\n        var listener: (() -> Unit)? = null\n    }\n}\n\n"
                "object Pacing {\n    @JvmStatic var listener: (() -> Unit)? = null\n}\n\n"
                "class Vault\ninternal constructor(\n    private val store: String,\n) : Any() {\n"
                "    private inline fun <T> locked(block: () -> T): T = block()\n}\n\n"
                "@JvmInline\nvalue class Latch(val bits: Int)\n\n@Serializable\nprivate data class Route(val id: String)\n"
            )
            (folder / "Labels.kt").write_text(
                'package com.tntmux.core.model\n\n@Suppress("A", "B") fun HostKey.label(): String = ""\n'
            )
            # tree-sitter-kotlin can't parse an annotated function type with two parameters.
            (folder / "Slots.kt").write_text(
                "package com.tntmux.core.model\n\n@Composable fun Slots(row: @Composable (String, () -> Unit) -> Unit) {}\n"
            )
            git(root, "init", "-q")
            sources = r8_unused.kotlin_sources(root)
        model = "com.tntmux.core.model"
        self.assertEqual(
            {
                (model, "KeyTimingKt", name)
                for name in ("timed", "total", "each")
            }
            | {(model, "HostKey", "guarded"), (model, "Vault", "locked")},
            sources.inline,
        )
        # Only a companion's @JvmStatic members have bridges: an object's static member is its only one.
        self.assertEqual(
            {
                (model, "HostKey", "getListener"),
                (model, "HostKey", "setListener"),
            },
            sources.bridges,
        )
        self.assertEqual(
            {f"{model}.KeyTimingKt", f"{model}.HostKeyKt"}, sources.empty
        )
        self.assertEqual({(model, "Latch")}, sources.value_classes)
        self.assertEqual({(model, "Route")}, sources.serializable)


class BaselineTest(unittest.TestCase):
    BASELINE = "# R8's list\na.B#c()\na.B#d()  # read by the nightly\n"

    def test_a_new_entry_and_a_stale_line_each_fail_with_their_fix(self):
        problems = list(
            r8_unused.problems(
                {"a.B#c()", "a.B#e()"}, *r8_unused.parse(self.BASELINE), None
            )
        )
        self.assertEqual(2, len(problems))
        self.assertRegex(
            problems[0],
            r"^a\.B#e\(\): nothing in the app uses it\. Delete it, make it private",
        )
        self.assertEqual(
            f"{r8_unused.BASELINE}:3: a.B#d(): R8 no longer lists it. Delete the line.",
            problems[1],
        )

    def test_a_line_the_change_adds_needs_a_reason(self):
        found = {"a.B#c()", "a.B#d()"}
        earlier = "a.B#c()\n"
        self.assertEqual(
            [],
            list(
                r8_unused.problems(
                    found, *r8_unused.parse(self.BASELINE), earlier
                )
            ),
        )
        unreasoned = r8_unused.parse("a.B#c()\na.B#d()\n")
        self.assertEqual(
            [
                f'{r8_unused.BASELINE}:2: a.B#d(): a line this change adds needs a reason, after " # ".'
            ],
            list(r8_unused.problems(found, *unreasoned, earlier)),
        )
        # A baseline the fork point lacks is the first one: its lines need no reason.
        self.assertEqual([], list(r8_unused.problems(found, *unreasoned, None)))

    def test_a_line_that_holds_no_entry_fails(self):
        for line in ("a.B#c() junk", "a.B#c()# no space", "  a.B#c()"):
            with self.subTest(line=line):
                self.assertEqual(
                    [
                        f'{r8_unused.BASELINE}:2: write the entry, then any reason after " # ".'
                    ],
                    list(
                        r8_unused.problems(
                            {"a.B#d()"},
                            *r8_unused.parse(f"a.B#d()\n{line}\n"),
                            None,
                        )
                    ),
                )

    def test_write_keeps_the_header_and_the_reasons_of_the_lines_that_stay(
        self,
    ):
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / "baseline.txt"
            path.write_text(self.BASELINE)
            r8_unused.write(
                {"a.B#d()", "a.B#a()"}, r8_unused.parse(self.BASELINE)[0], path
            )
            self.assertEqual(
                "# R8's list\na.B#a()\na.B#d()  # read by the nightly\n",
                path.read_text(),
            )

    def test_check_reads_the_baseline_at_the_fork_point(self):
        with tempfile.TemporaryDirectory() as scratch:
            root = Path(scratch)
            usage = root / "usage.txt"
            usage.write_text(
                "com.tntmux.A:\n    public final void a()\n    public final void b()\n"
            )
            baseline = root / r8_unused.BASELINE
            baseline.parent.mkdir(parents=True)
            baseline.write_text("com.tntmux.A#a()\n")
            git(root, "init", "-q")
            git(root, "add", ".")
            git(root, "commit", "-qm", "base")
            for lines, result in (
                ("com.tntmux.A#a()\ncom.tntmux.A#b()\n", 1),
                (
                    "com.tntmux.A#a()\ncom.tntmux.A#b()  # the nightly calls it\n",
                    0,
                ),
            ):
                with self.subTest(lines=lines):
                    baseline.write_text(lines)
                    with contextlib.redirect_stdout(io.StringIO()) as output:
                        self.assertEqual(
                            result,
                            r8_unused.main(
                                ["check", str(usage), "--base", "HEAD"], root
                            ),
                        )
                    self.assertIn(
                        f"r8_unused.py: 2 entries, problems: {result}",
                        output.getvalue(),
                    )


if __name__ == "__main__":
    unittest.main()
