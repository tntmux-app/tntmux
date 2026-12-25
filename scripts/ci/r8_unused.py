#!/usr/bin/env python3
"""Checks the app's code that nothing in the app uses, as R8 lists it, against android/app/r8-unused-baseline.txt.

    r8_unused.py check <usage.txt> [--base REF]
    r8_unused.py write <usage.txt>

R8 writes the classes and members it removes, because nothing the app keeps reaches them, to usage.txt. Built with
its optimizer off (scripts/android/run-r8-unused.sh), the list holds only that code, not code the optimizer inlines.
This script keeps the app's own entries (com.tntmux, less the generated bindings in com.tntmux.ffi), one line each.
It leaves out what the Kotlin compiler generates, or copies into its callers, which no source line can delete:
- the members that data classes, enums, value classes, default arguments, lambdas, and delegates bring, and the
  static bridges of a companion object's `@JvmStatic` members;
- every constructor with no parameters, since Kotlin adds one when each parameter has a default, and the
  constructors of `@Serializable` classes, which decoding bypasses;
- static final primitive and String fields, which hold `const val`s; `inline` functions; and a file's class when it
  holds nothing else;
- anonymous classes, and the classes inside an unused class.
ast-grep lists those declarations in the sources (RULES). It names inline functions and a companion's `@JvmStatic`
members by the class that declares them and their name, so this script also leaves out an unused overload of one.

It also leaves out test hooks, by name: a class or a member whose name ends in Testing (`layoutForTesting`, R8's
`getVotedForTesting$termlib()`), and what such a class holds. ast-grep's kotlin-test-hook rule (lint/ast-grep/rules)
refuses those names in main code, and each hook that stays carries its reason there. A file's class whose every
declaration is a hook is named for its file, so R8's list keeps it.

`check` fails on an entry the baseline doesn't list, and on a baseline line that R8 no longer lists, so the baseline
only shrinks, apart from its exceptions: a line the change adds since REF (default: TNTMUX_CI_BASE, else
origin/main) needs a reason, after " # ". `write` rewrites the baseline to R8's list, and keeps the reasons of the
lines that stay.
"""

import argparse
from collections import defaultdict, namedtuple
import json
import os
from pathlib import Path
import re
import subprocess
import sys

import base_ref

ROOT = Path(__file__).resolve().parents[2]
BASELINE = "android/app/r8-unused-baseline.txt"
SOURCES = ":(glob)android/**/src/main/kotlin/**/*.kt"
OWN = "com.tntmux."
BINDINGS = "com.tntmux.ffi."
GENERATED_CLASS = re.compile(
    r"\.R(\$\w+)?$|\$\$|\bComposableSingletons\b|\$WhenMappings$|\$DefaultImpls$|\$\d+$"
)
GENERATED_MEMBER = re.compile(
    r"(component\d+|equals|hashCode|toString|getEntries|\$values|\$stable|Companion|INSTANCE"
    r"|box-impl|unbox-impl|constructor-impl|equals-impl0?|hashCode-impl|toString-impl"
    r"|access\$.*|.*\$default|.*\$lambda\$.*|lambda\$.*|.*\$annotations|.*\$delegate"
    r"|.*\$suspendImpl|.*\$\$.*)"
)
# Generated when they return their own class: a data class's copy, and an enum's values and valueOf.
OWN_TYPE_MEMBERS = {"copy", "values", "valueOf"}
# A value class in a signature appends "-" and a 7-character hash to the member's name.
MANGLED = re.compile(r"-[\w-]{7}$")
GENERATED_PARAMETERS = (
    "kotlin.jvm.internal.DefaultConstructorMarker",
    "SerializationConstructorMarker",
)
# A name kotlin-test-hook covers, once what R8 appends after the source name is gone: a value class's mangling, an
# internal member's module ($desktop), and a local function's name ($helper).
TEST_HOOK = re.compile(r"Testing$")
CONSTANT = re.compile(
    r"\bstatic final (?:int|long|boolean|float|double|byte|short|char|java\.lang\.String) "
)
METHOD = re.compile(r"([\w$<>-]+)\(([^)]*)\)$")
LINE = re.compile(r"(\S+)(?:\s+#\s*(.*))?$")

# The declarations that compile to code nothing calls, and the scopes they're in (ast-grep's rules, run inline).
RULES = """
id: package
language: kotlin
rule: {kind: package_header, has: {kind: identifier, pattern: $NAME}}
---
id: scope
language: kotlin
rule:
  any:
    - {kind: class_declaration, has: {kind: type_identifier, pattern: $NAME}}
    - {kind: object_declaration, has: {kind: type_identifier, pattern: $NAME}}
    - kind: companion_object
---
id: inline
language: kotlin
rule:
  kind: function_declaration
  all:
    - has: {kind: simple_identifier, pattern: $NAME}
    - has: {kind: modifiers, has: {kind: function_modifier, regex: ^inline$}}
---
id: jvm-static-function
language: kotlin
rule:
  kind: function_declaration
  all:
    - has: {kind: simple_identifier, pattern: $NAME}
    - has: {kind: modifiers, has: {kind: annotation, regex: ^@(kotlin\\.jvm\\.)?JvmStatic$}}
---
id: jvm-static-property
language: kotlin
rule:
  kind: property_declaration
  all:
    - has: {kind: variable_declaration, has: {kind: simple_identifier, pattern: $NAME}}
    - has: {kind: modifiers, has: {kind: annotation, regex: ^@(kotlin\\.jvm\\.)?JvmStatic$}}
---
id: value-class
language: kotlin
rule:
  kind: class_declaration
  all:
    - has: {kind: type_identifier, pattern: $NAME}
    - has: {kind: modifiers, has: {kind: class_modifier, regex: ^value$}}
---
id: serializable
language: kotlin
rule:
  kind: class_declaration
  all:
    - has: {kind: type_identifier, pattern: $NAME}
    - has: {kind: modifiers, has: {kind: annotation, regex: ^@(kotlinx\\.serialization\\.)?Serializable\\b}}
---
id: parse-error
language: kotlin
rule: {kind: ERROR}
---
id: top-level-code
language: kotlin
rule:
  any: [{kind: function_declaration}, {kind: property_declaration}]
  inside: {kind: source_file}
  not: {has: {kind: modifiers, has: {any: [{kind: function_modifier, regex: ^inline$}, {kind: property_modifier, regex: ^const$}]}}}
"""

# By package, the declaring class's simple name (a file's class for a top-level function), and name: inline
# functions; and a companion's @JvmStatic members, whose static bridges the outer class declares. By class name:
# files' classes that hold only constants and inline functions. By package and simple name: value classes, and
# @Serializable classes.
Sources = namedtuple(
    "Sources", "inline bridges empty value_classes serializable"
)


def package(name):
    """The package of a class name: the parts before the first capitalized one."""
    parts = name.split(".")
    return ".".join(
        next(
            (
                [*parts[:i]]
                for i, part in enumerate(parts)
                if part[:1].isupper()
            ),
            parts[:-1],
        )
    )


def accessors(name):
    """A property's getter and setter names."""
    if re.match(r"is[A-Z]", name):
        return {name, "set" + name[2:]}
    return {
        "get" + name[:1].upper() + name[1:],
        "set" + name[:1].upper() + name[1:],
    }


def kotlin_sources(root):
    """What the app's Kotlin main sources declare that compiles to code nothing calls (Sources), as ast-grep finds it."""
    listed = subprocess.run(
        [
            "git",
            "ls-files",
            "--cached",
            "--others",
            "--exclude-standard",
            "--",
            SOURCES,
        ],
        cwd=root,
        check=True,
        capture_output=True,
        text=True,
    ).stdout.split()
    listed = [path for path in listed if (root / path).is_file()]
    found = Sources(set(), set(), set(), set(), set())
    if not listed:
        return found
    try:
        scan = subprocess.run(
            [
                "ast-grep",
                "scan",
                "--inline-rules",
                RULES,
                "--json=stream",
                *listed,
            ],
            cwd=root,
            check=True,
            capture_output=True,
            text=True,
        ).stdout
    except FileNotFoundError:
        sys.exit(
            "r8_unused.py: ast-grep isn't on PATH. scripts/android/run-r8-unused.sh puts the pinned one there."
        )
    matches = defaultdict(list)
    for line in scan.splitlines():
        match = json.loads(line)
        offsets = match["range"]["byteOffset"]
        name = (
            match.get("metaVariables", {})
            .get("single", {})
            .get("NAME", {})
            .get("text")
        )
        matches[match["file"]].append(
            (match["ruleId"], offsets["start"], offsets["end"], name)
        )
    for path in listed:
        where = next(
            (name for rule, _, _, name in matches[path] if rule == "package"),
            None,
        )
        if not where:
            continue
        scopes = [
            (start, end, name or "Companion")
            for rule, start, end, name in matches[path]
            if rule == "scope"
        ]
        for rule, start, end, name in matches[path]:
            # The scopes around the declaration, innermost first.
            around = sorted(
                (
                    s
                    for s in scopes
                    if s[0] <= start
                    and end <= s[1]
                    and (s[0], s[1]) != (start, end)
                ),
                key=lambda s: s[1] - s[0],
            )
            owner = around[0][2] if around else f"{Path(path).stem}Kt"
            if rule == "inline":
                found.inline.add((where, owner, name))
            elif (
                rule.startswith("jvm-static")
                and owner == "Companion"
                and len(around) > 1
            ):
                names = (
                    {name} if rule == "jvm-static-function" else accessors(name)
                )
                found.bridges.update((where, around[1][2], n) for n in names)
            elif rule == "value-class":
                found.value_classes.add((where, name))
            elif rule == "serializable":
                found.serializable.add((where, name))
        # A file ast-grep can't parse whole may hide top-level code, so its class is never taken for empty.
        if not any(
            rule in ("top-level-code", "parse-error")
            for rule, *_ in matches[path]
        ):
            found.empty.add(f"{where}.{Path(path).stem}Kt")
    return found


def generated(owner, member, method, name, sources):
    """Whether the compiler, not a line of source, declares this member (see the module's docstring)."""
    plain, where, simple = (
        MANGLED.sub("", name),
        package(owner),
        re.split(r"[.$]", owner)[-1],
    )
    static = " static " in f" {member} "
    if (
        GENERATED_MEMBER.fullmatch(plain)
        or (where, simple, name.split("$")[0]) in sources.inline
        or (static and (where, simple, name) in sources.bridges)
    ):
        return True
    if method and plain in OWN_TYPE_MEMBERS:
        return (
            member[: member.rindex(name + "(")].split()[-1].removesuffix("[]")
            == owner
        )
    if (where, simple) in sources.value_classes and not static:
        # A value class's code is in its static functions; its instance members only box and call them.
        return True
    if not method:
        return bool(CONSTANT.search(member))
    return name == "<init>" and (
        not method[2]
        or method[2].endswith(GENERATED_PARAMETERS)
        or (where, simple) in sources.serializable
    )


def is_test_hook(owner, name=None):
    """Whether a class, or a member, is named as a test hook, or sits in a class that is."""
    if any(
        TEST_HOOK.search(part) for part in owner.rsplit(".", 1)[-1].split("$")
    ):
        return True
    if name is None:
        return False
    plain = MANGLED.sub("", name.split("$")[0])
    # A property named testing has the accessors getTesting and setTesting, which the rule doesn't cover.
    return bool(TEST_HOOK.search(plain)) and not re.fullmatch(
        r"(?:get|set)Testing", plain
    )


def unused(usage, sources):
    """The app's own entries in R8's list, without the compiler's generated and inlined code."""
    whole, members, owner = [], [], None
    for line in usage.splitlines():
        if not line.startswith(" "):
            owner = line.rstrip(":")
            if not line.endswith(":") and owner.startswith(OWN):
                whole.append(owner)
            continue
        member = line.strip()
        method = METHOD.search(member)
        name = method[1] if method else member.split()[-1]
        if (
            owner.startswith(OWN)
            and not generated(owner, member, method, name, sources)
            and not is_test_hook(owner, name)
        ):
            members.append(
                (
                    owner,
                    f"{owner}#{name}({method[2]})"
                    if method
                    else f"{owner}#{name}",
                )
            )
    classes = [
        c
        for c in whole
        if not c.startswith(BINDINGS)
        and not GENERATED_CLASS.search(c)
        and c not in sources.empty
        and not is_test_hook(c)
    ]
    inside = tuple(c + "$" for c in classes)
    entries = {c for c in classes if not c.startswith(inside)}
    entries.update(
        entry
        for owner, entry in members
        if not owner.startswith(BINDINGS)
        and not GENERATED_CLASS.search(owner)
        and not owner.startswith(inside)
    )
    return entries


def parse(text):
    """Each baseline line's entry and its reason (None without one), with the line's number; and the numbers of the
    lines that hold no entry."""
    lines, malformed = {}, []
    for number, line in enumerate(text.splitlines(), 1):
        if line.strip() and not line.startswith("#"):
            match = LINE.match(line)
            if match:
                lines[match[1]] = (match[2], number)
            else:
                malformed.append(number)
    return lines, malformed


def base_baseline(base, root):
    """The baseline where the change forked from base, or None when it had none."""
    try:
        resolved = base_ref.resolve(base, root)
    except ValueError as error:
        sys.exit(f"r8_unused.py: {error}")
    if resolved.fresh:
        return None
    fork = subprocess.run(
        ["git", "merge-base", resolved.commit, "HEAD"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    if fork.returncode:
        sys.exit(
            f"r8_unused.py: no fork point with {base}: fetch it, or name it with --base"
        )
    shown = subprocess.run(
        ["git", "show", f"{fork.stdout.strip()}:{BASELINE}"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    return shown.stdout if shown.returncode == 0 else None


def problems(found, baseline, malformed, earlier):
    for number in malformed:
        yield f'{BASELINE}:{number}: write the entry, then any reason after " # ".'
    for entry in sorted(found - baseline.keys()):
        yield (
            f"{entry}: nothing in the app uses it. Delete it, make it private if only its own class uses it, or "
            f'move it to the tests that use it. To keep it, add it to {BASELINE} with a reason after " # ".'
        )
    for entry in sorted(baseline.keys() - found):
        yield f"{BASELINE}:{baseline[entry][1]}: {entry}: R8 no longer lists it. Delete the line."
    if earlier is not None:
        for entry in sorted(baseline.keys() - parse(earlier)[0].keys()):
            reason, number = baseline[entry]
            if not reason:
                yield f'{BASELINE}:{number}: {entry}: a line this change adds needs a reason, after " # ".'


def write(found, baseline, path):
    header = (
        [
            line
            for line in path.read_text(encoding="utf-8").splitlines()
            if line.startswith("#")
        ]
        if path.exists()
        else []
    )
    lines = [
        f"{entry}  # {baseline[entry][0]}"
        if baseline.get(entry, (None,))[0]
        else entry
        for entry in sorted(found)
    ]
    path.write_text("\n".join(header + lines) + "\n", encoding="utf-8")


def main(argv=None, root=ROOT):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("mode", choices=("check", "write"))
    parser.add_argument("usage", type=Path)
    parser.add_argument(
        "--base", default=os.environ.get("TNTMUX_CI_BASE") or "origin/main"
    )
    args = parser.parse_args(argv)
    found = unused(args.usage.read_text(encoding="utf-8"), kotlin_sources(root))
    path = root / BASELINE
    baseline, malformed = (
        parse(path.read_text(encoding="utf-8")) if path.exists() else ({}, [])
    )
    if args.mode == "write":
        write(found, baseline, path)
        print(f"r8_unused.py: wrote {len(found)} entries to {BASELINE}")
        return 0
    failed = list(
        problems(found, baseline, malformed, base_baseline(args.base, root))
    )
    for problem in failed:
        print(problem)
    print(f"r8_unused.py: {len(found)} entries, problems: {len(failed)}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
