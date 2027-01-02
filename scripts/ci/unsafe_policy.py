#!/usr/bin/env python3
"""The workspace's audited `unsafe` exceptions, held to their pinned sizes.

Rust code is `unsafe_code = "deny"` everywhere (workspace lints, which every crate
keeps). Only the modules listed in ALLOWED_MODULES may use `unsafe`, each for its
exact pinned count: blocks, `unsafe fn`, `unsafe extern` and edition 2024's
`#[unsafe(...)]` attributes all count, tests included. Comments, strings and character
literals don't. No other source may name the `unsafe_code` lint, or pull in code the
scan can't see (`include!`, `#[path]`).

`raw_output.rs` calls whatever address it is registered with, so registering is unsafe
in all but name: only the app's RawPaneOutput, which passes its own callback, may call
`registerRawOutput`, and in Rust only the facade defines `register_raw_output`.

Changing any of this is a reviewed change to this file.
"""

from pathlib import Path
import re
import subprocess
import sys

MODULE = "crates/tntmux-ffi/src/raw_output.rs"
UNSAFE_COUNT = 4
ALLOWED_MODULES = {
    "crates/tntmux-ffi/src/raw_output.rs": 4,
    "crates/tntmux-vt/src/vterm_sys.rs": 25,
}
FACADE = "crates/tntmux-ffi/src/core.rs"
REGISTRAR = "android/ffi/src/main/kotlin/com/tntmux/ffi/RawPaneOutput.kt"
# Any `include` (a renamed `include!` too; `include_str!`/`include_bytes!` are other words),
# and a `path =` anywhere in an attribute (`cfg_attr` included).
HIDDEN_SOURCE = re.compile(r"\binclude\b|#\s*!?\s*\[[^\]]*\bpath\s*=")
RAW_STRING = re.compile(r'(?:b|c)?r(#*)"')
CHAR = re.compile(r"'(?:\\(?:u\{[0-9a-fA-F]+\}|x[0-9a-fA-F]{2}|.)|[^\\'])'")


def code(text):
    """Rust source with comments, strings and character literals blanked out, so only
    code tokens remain (line breaks kept)."""
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith("//", i):
            end = text.find("\n", i)
            i = n if end < 0 else end
        elif text.startswith("/*", i):
            depth, i = 1, i + 2
            while i < n and depth:
                if text.startswith("/*", i):
                    depth, i = depth + 1, i + 2
                elif text.startswith("*/", i):
                    depth, i = depth - 1, i + 2
                else:
                    out.append("\n" if text[i] == "\n" else "")
                    i += 1
            out.append(" ")
        elif (
            c in "bcr"
            and (raw := RAW_STRING.match(text, i))
            and (i == 0 or not (text[i - 1].isalnum() or text[i - 1] == "_"))
        ):
            close = '"' + raw.group(1)
            end = text.find(close, raw.end())
            i = n if end < 0 else end + len(close)
            out.append('""')
        elif c == '"':
            i += 1
            while i < n and text[i] != '"':
                i += 2 if text[i] == "\\" else 1
            i += 1
            out.append('""')
        elif c == "'":
            # A character literal ('x', '\n', '\u{1F600}'), or a lifetime or label ('a).
            literal = CHAR.match(text, i)
            if literal:
                i = literal.end()
                out.append("' '")
            else:
                out.append(c)
                i += 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def count_unsafe(text):
    return len(re.findall(r"\bunsafe\b", code(text)))


def check(root):
    root = Path(root)
    lints = (root / "Cargo.toml").read_text()
    for lint in (
        r'unsafe_code\s*=\s*"deny"',
        r'undocumented_unsafe_blocks\s*=\s*"deny"',
    ):
        if not re.search(lint, lints):
            raise ValueError(
                "the workspace lints must keep "
                + lint.replace("\\s*", " ").replace("\\", "")
            )

    def files(pattern):
        listed = subprocess.check_output(
            [
                "git",
                "-C",
                str(root),
                "ls-files",
                "-co",
                "--exclude-standard",
                "-z",
                "--",
                pattern,
            ],
            text=True,
        ).split("\0")
        return [
            name
            for name in listed
            if name
            and not name.startswith(("third_party/", "target/"))
            and (root / name).is_file()
        ]

    for manifest in files("crates/*/Cargo.toml"):
        if not re.search(
            r"^\[lints\]\s*\nworkspace\s*=\s*true",
            (root / manifest).read_text(),
            re.MULTILINE,
        ):
            raise ValueError(
                f"{manifest} must keep the workspace lints ([lints] workspace = true)"
            )
    allowed_names = ", ".join(sorted(ALLOWED_MODULES))
    found = {}
    for name in files("*.rs"):
        text = code((root / name).read_text())
        if HIDDEN_SOURCE.search(text):
            raise ValueError(
                f"include! and #[path] would hide code from this check: {name}"
            )
        uses = len(re.findall(r"\bunsafe\b", text))
        if name in ALLOWED_MODULES:
            found[name] = uses
            continue
        if uses:
            raise ValueError(
                f"unsafe is allowed only in {allowed_names}: {name} has {uses}"
            )
        if re.search(r"\bunsafe_code\b", text):
            raise ValueError(
                f"only {allowed_names} may name the unsafe_code lint: {name}"
            )
        if name != FACADE and re.search(r"\bregister_raw_output\b", text):
            raise ValueError(
                f"only {FACADE} may define register_raw_output: {name}"
            )
    for name in files("*.kt"):
        if name != REGISTRAR and re.search(
            r"\bregisterRawOutput\b", (root / name).read_text()
        ):
            raise ValueError(
                f"only {REGISTRAR} may register raw output: {name}"
            )
    # Without an allowed module there is no exception for it, which is stricter still.
    for module, expected in sorted(ALLOWED_MODULES.items()):
        if (root / module).is_file() and found.get(module, 0) != expected:
            raise ValueError(
                f"{module} must have exactly {expected} unsafe uses (a reviewed change to "
                f"scripts/ci/unsafe_policy.py), found {found.get(module, 0)}"
            )


if __name__ == "__main__":
    try:
        check(Path(__file__).resolve().parents[2])
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        print("unsafe policy: " + str(error), file=sys.stderr)
        sys.exit(1)
