"""Tests for scripts/ci/unsafe_policy.py."""

from pathlib import Path
import subprocess
import tempfile
import unittest

import unsafe_policy

LINTS = '[workspace.lints.rust]\nunsafe_code = "deny"\n\n[workspace.lints.clippy]\nundocumented_unsafe_blocks = "deny"\n'
CRATE = '[package]\nname = "a"\n\n[lints]\nworkspace = true\n'
MODULE_TEXT = (
    "#![allow(unsafe_code)]\n"
    + "fn f() { unsafe { g() } }\n" * unsafe_policy.UNSAFE_COUNT
)


class Lexing(unittest.TestCase):
    def test_counts_code_tokens_only(self):
        text = """
            // unsafe in a line comment
            /* unsafe in /* a nested */ block comment */
            let a = "unsafe in a string \\" still";
            let b = r#"unsafe in a "raw" string"#;
            let c = b"unsafe bytes";
            let d = 'u'; let e = '\\''; let f: &'static str = "x";
            #![allow(unsafe_code)]
            unsafe { real() }
            #[unsafe(no_mangle)]
            pub unsafe extern "C" fn g() {}
        """
        self.assertEqual(unsafe_policy.count_unsafe(text), 3)
        self.assertEqual(unsafe_policy.count_unsafe("fn r#unsafe_ish() {}"), 0)
        self.assertEqual(
            unsafe_policy.count_unsafe("for x in y { unsafe { z() } }"), 1
        )

    def test_the_repository_holds_the_exception_at_its_pinned_size(self):
        unsafe_policy.check(Path(__file__).resolve().parents[2])


class Fixtures(unittest.TestCase):
    def repo(self, files):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name)
        for name, text in {
            "Cargo.toml": LINTS,
            "crates/a/Cargo.toml": CRATE,
            unsafe_policy.MODULE: MODULE_TEXT,
            **files,
        }.items():
            if text is None:
                continue
            (root / name).parent.mkdir(parents=True, exist_ok=True)
            (root / name).write_text(text)
        subprocess.run(["git", "init", "-q", str(root)], check=True)
        return root

    def refused(self, files, message):
        with self.assertRaisesRegex(ValueError, message):
            unsafe_policy.check(self.repo(files))

    def test_a_clean_workspace_passes(self):
        unsafe_policy.check(
            self.repo(
                {"crates/a/src/lib.rs": "// no unsafe here\nfn safe() {}\n"}
            )
        )

    def test_unsafe_anywhere_else_is_refused(self):
        self.refused(
            {"crates/a/src/lib.rs": "fn f() { unsafe { g() } }\n"},
            "allowed only in",
        )
        self.refused(
            {
                "crates/a/tests/t.rs": '#[unsafe(no_mangle)]\npub extern "C" fn f() {}\n'
            },
            "allowed only in",
        )

    def test_naming_the_lint_or_hiding_sources_elsewhere_is_refused(self):
        self.refused(
            {"crates/a/src/lib.rs": "#![expect(unsafe_code)]\n"},
            "unsafe_code lint",
        )
        self.refused(
            {"crates/a/src/lib.rs": "#![allow(dead_code, unsafe_code)]\n"},
            "unsafe_code lint",
        )
        self.refused(
            {
                "crates/a/src/lib.rs": '#[expect(unsafe_code, reason = "x")]\nmod m {}\n'
            },
            "unsafe_code lint",
        )
        self.refused(
            {"crates/a/src/lib.rs": 'include!("gen.in");\n'}, "hide code"
        )
        self.refused(
            {"crates/a/src/lib.rs": '#[path = "gen.in"]\nmod m;\n'}, "hide code"
        )
        self.refused(
            {
                "crates/a/src/lib.rs": '#[cfg_attr(all(), path = "gen.in")]\nmod m;\n'
            },
            "hide code",
        )
        self.refused(
            {"crates/a/src/lib.rs": 'use core::include as i;\ni!("gen.in");\n'},
            "hide code",
        )
        unsafe_policy.check(
            self.repo(
                {
                    "crates/a/src/lib.rs": 'const T: &str = include_str!("t.txt");\nlet path = 1;\n'
                }
            )
        )
        self.refused(
            {"crates/a/Cargo.toml": '[package]\nname = "a"\n'},
            "workspace lints",
        )

    def test_only_the_app_registrar_registers_raw_output(self):
        unsafe_policy.check(
            self.repo(
                {
                    unsafe_policy.REGISTRAR: "fun r(core: TntmuxCore) = core.registerRawOutput(1uL)\n",
                    unsafe_policy.FACADE: "pub fn register_raw_output(&self, address: u64) {}\n",
                }
            )
        )
        self.refused(
            {
                "android/app/src/main/kotlin/X.kt": "core.registerRawOutput(1uL)\n"
            },
            "only .*may register",
        )
        self.refused(
            {
                "crates/a/src/lib.rs": "fn f(c: &Core) { c.register_raw_output(1) }\n"
            },
            "may define register_raw_output",
        )
        self.refused(
            {
                "crates/tntmux-ffi/src/lib.rs": "fn f(c: &Core) { c.register_raw_output(1) }\n"
            },
            "may define register_raw_output",
        )

    def test_the_modules_count_is_pinned(self):
        self.refused(
            {unsafe_policy.MODULE: MODULE_TEXT + "fn h() { unsafe { g() } }\n"},
            "exactly",
        )
        self.refused({unsafe_policy.MODULE: "fn f() {}\n"}, "exactly")
        # Every additional allowed module is held to its own pinned count too.
        vt_module = "crates/tntmux-vt/src/vterm_sys.rs"
        vt_count = unsafe_policy.ALLOWED_MODULES[vt_module]
        vt_text = (
            "#![allow(unsafe_code)]\n"
            + "fn f() { unsafe { g() } }\n" * vt_count
        )
        unsafe_policy.check(self.repo({vt_module: vt_text}))
        self.refused(
            {vt_module: vt_text + "fn h() { unsafe { g() } }\n"}, "exactly"
        )
        # Without the module there is no exception: stricter, so it passes, and its unsafe can't move.
        unsafe_policy.check(self.repo({unsafe_policy.MODULE: None}))
        self.refused(
            {unsafe_policy.MODULE: None, "crates/a/src/raw.rs": MODULE_TEXT},
            "allowed only in",
        )

    def test_the_workspace_lints_must_stay_deny(self):
        self.refused(
            {
                "Cargo.toml": LINTS.replace(
                    'unsafe_code = "deny"', 'unsafe_code = "warn"'
                )
            },
            "unsafe_code",
        )
        self.refused(
            {
                "Cargo.toml": LINTS.replace(
                    'undocumented_unsafe_blocks = "deny"', ""
                )
            },
            "undocumented",
        )


if __name__ == "__main__":
    unittest.main()
