#!/usr/bin/env python3
"""Check package cycles in owned Android and compiled terminal Kotlin sources.

Imports and qualified references resolve to source declarations or Android's
generated R and BuildConfig in a scanned package. Stars conservatively depend
on their source package. The checker reads source syntax without type resolution.
The allowances must exactly match the remaining cyclic edges and may only
shrink relative to the base. On first use, each allowance is bounded by the
cycles in its source scope at the base commit.
"""

import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

import android_sources
import termlib_sources

ROOT = Path(__file__).resolve().parents[2]
SOURCES = android_sources.APP_KOTLIN
ALLOWANCE = "scripts/ci/package-cycle-allowance.json"
TERMLIB_ALLOWANCE = "scripts/ci/terminal-package-cycle-allowance.json"
TERMLIB_KOTLIN = "android/termlib/src/main/kotlin/"
TERMLIB = "third_party/termlib"
UPSTREAM_KOTLIN = termlib_sources.KOTLIN + "/"
TERMLIB_BUILD = "android/termlib/build.gradle.kts"
TERMLIB_PATCHES = "android/termlib/patches/"
IDENT = r"(?:[^\W\d]\w*|`[^`\n]+`)"
NAME = IDENT + r"(?:\s*\.\s*" + IDENT + r")*"


def code(text, strings=None):
    """Blank comments/literals in place, so offsets and templates stay. Optionally collect string spans."""
    out = list(text)

    def blank(a, b):
        for k in range(a, b):
            if text[k] != "\n":
                out[k] = " "

    def scan(i, template=False):
        braces = 0
        while i < len(text):
            start = i
            if text.startswith("//", i):
                end = text.find("\n", i)
                i = len(text) if end < 0 else end
                blank(start, i)
            elif text.startswith("/*", i):
                depth, i = 1, i + 2
                while i < len(text) and depth:
                    if text.startswith("/*", i):
                        depth, i = depth + 1, i + 2
                    elif text.startswith("*/", i):
                        depth, i = depth - 1, i + 2
                    else:
                        i += 1
                if depth:
                    raise ValueError("unterminated Kotlin comment")
                blank(start, i)
            elif text[i] == "`":
                end = text.find("`", i + 1)
                if end < 0:
                    raise ValueError("unterminated Kotlin identifier")
                i = end + 1
            elif text[i] in "\"'":
                quote = '"""' if text.startswith('"""', i) else text[i]
                opening = i
                i += len(quote)
                blank(start, i)
                while i < len(text) and not text.startswith(quote, i):
                    start = i
                    if quote != "'" and text.startswith("${", i):
                        blank(i, i + 2)
                        i = scan(i + 2, True)
                    elif (
                        quote != "'"
                        and text[i] == "$"
                        and re.match(IDENT, text[i + 1 :])
                    ):
                        blank(i, i + 1)
                        i += 1
                        match = re.match(IDENT, text[i:])
                        i += match.end()
                    else:
                        i += 2 if text[i] == "\\" and quote != '"""' else 1
                        blank(start, min(i, len(text)))
                if i >= len(text):
                    raise ValueError("unterminated Kotlin literal")
                end = i + len(quote)
                if len(quote) == 3:
                    while end < len(text) and text[end] == '"':
                        end += 1
                if strings is not None and quote != "'":
                    strings.append((opening, end))
                blank(i, end)
                i = end
            elif template and text[i] == "}" and braces == 0:
                blank(i, i + 1)
                return i + 1
            else:
                if text[i] == "{":
                    braces += 1
                elif text[i] == "}":
                    braces -= 1
                i += 1
        if template:
            raise ValueError("unterminated Kotlin template")
        return i

    scan(0)
    return "".join(out)


def normalized(name):
    return re.sub(r"\s+", "", name).replace("`", "")


def graph(files):
    """Return package edges and their source witnesses from path -> source text."""
    if not files:
        raise ValueError("no app Kotlin sources found")
    parsed, symbols = [], {}
    for path, text in sorted(files.items()):
        source = code(text)
        package = re.search(r"^\s*package\s+(" + NAME + ")", source, re.M)
        if not package:
            raise ValueError(f"{path}: missing package declaration")
        package = normalized(package[1])
        # Only declarations outside bodies and parameter lists own package-level symbols. Member and
        # nested imports resolve through their outer class/object declaration.
        depth = paren_depth = 0
        tokens = list(re.finditer(IDENT + r"|->|[@<>{}():=.,?]", source))
        for index, token in enumerate(tokens):
            word = token[0]
            if word == "{":
                depth += 1
            elif word == "}":
                depth -= 1
            elif word == "(":
                paren_depth += 1
            elif word == ")":
                paren_depth -= 1
            elif (
                depth == 0
                and paren_depth == 0
                and word
                in {
                    "class",
                    "interface",
                    "object",
                    "typealias",
                    "fun",
                    "val",
                    "var",
                }
            ):
                following = tokens[index + 1 :]
                names = []
                if word in {"fun", "val", "var"}:
                    angle = parens = 0
                    previous = ""
                    j = 0
                    while j < len(following):
                        value = following[j][0]
                        if value == "@":
                            # Receiver/type-use annotations may have a use-site
                            # target, qualified name, and balanced arguments.
                            j += 1
                            if (
                                j + 1 < len(following)
                                and following[j + 1][0] == ":"
                            ):
                                j += 2
                            j += 1
                            while (
                                j + 1 < len(following)
                                and following[j][0] == "."
                            ):
                                j += 2
                            if j < len(following) and following[j][0] == "(":
                                nesting = 1
                                j += 1
                                while j < len(following) and nesting:
                                    nesting += (following[j][0] == "(") - (
                                        following[j][0] == ")"
                                    )
                                    j += 1
                            continue
                        # A property's final name follows its optional receiver. Read it before
                        # its type, delegate or accessor; those expressions declare no symbols.
                        if (
                            word != "fun"
                            and not angle
                            and not parens
                            and re.fullmatch(IDENT, value)
                            and (
                                j + 1 == len(following)
                                or following[j + 1][0] not in {".", "<", "?"}
                            )
                        ):
                            names = [value]
                            break
                        if value == "<":
                            angle += 1
                        elif value == ">":
                            angle -= 1
                        elif angle == 0 and value == "(":
                            if (
                                word == "fun"
                                and parens == 0
                                and re.fullmatch(IDENT, previous)
                            ):
                                names = [previous]
                                break
                            parens += 1
                        elif value == ")":
                            parens -= 1
                            if word != "fun" and parens == 0 and not previous:
                                break
                        elif (
                            value in {":", "=", "{"}
                            and not angle
                            and not parens
                        ):
                            if word != "fun" and re.fullmatch(IDENT, previous):
                                names = [previous]
                            break
                        if (
                            word != "fun"
                            and parens == 1
                            and re.fullmatch(IDENT, value)
                        ):
                            names.append(value)
                        previous = value
                        j += 1

                elif following and re.fullmatch(IDENT, following[0][0]):
                    names = [following[0][0]]
                for name in names:
                    symbols[package + "." + normalized(name)] = package
        parsed.append((path, package, source))
    edges = defaultdict(set)
    packages = {package for _, package, _ in parsed}

    def owner(name):
        while "." in name:
            if name in symbols:
                return symbols[name]
            package, symbol = name.rsplit(".", 1)
            if symbol in {"R", "BuildConfig"} and package in packages:
                return package
            name = package
        return None

    for path, package, source in parsed:

        def edge(target, offset, reference):
            if target and target != package:
                line = source.count("\n", 0, offset) + 1
                edges[package, target].add(f"{path}:{line}: {reference}")

        imports = (
            r"(?:^|;)\s*import\s+("
            + NAME
            + r")(\s*\.\s*\*)?(?:\s+as\s+"
            + IDENT
            + ")?"
        )
        for match in re.finditer(imports, source, re.M):
            name = normalized(match[1])
            edge(
                name if match[2] and name in packages else owner(name),
                match.start(1),
                match[0].strip(),
            )
        for match in re.finditer(r"(?<![\w`])" + NAME, source):
            name = normalized(match[0])
            if "." in name:
                edge(owner(name), match.start(), name)
    return dict(edges)


def cyclic_edges(edges):
    """An edge is cyclic exactly when its target can reach its source."""
    adjacency = defaultdict(set)
    for a, b in edges:
        adjacency[a].add(b)

    def reaches(start, goal):
        pending, seen = [start], set()
        while pending:
            node = pending.pop()
            if node == goal:
                return True
            if node not in seen:
                seen.add(node)
                pending.extend(adjacency[node])
        return False

    return {edge for edge in edges if reaches(edge[1], edge[0])}


def allowance(text):
    data = json.loads(text)
    if (
        not isinstance(data, dict)
        or set(data) != {"cyclic_edges"}
        or not isinstance(data["cyclic_edges"], list)
    ):
        raise ValueError("allowance must contain cyclic_edges only")
    edges = data["cyclic_edges"]
    if any(
        not isinstance(e, list)
        or len(e) != 2
        or any(not isinstance(x, str) or not x for x in e)
        or e[0] == e[1]
        for e in edges
    ):
        raise ValueError("invalid cyclic edge")
    result = {tuple(e) for e in edges}
    if len(result) != len(edges):
        raise ValueError("duplicate cyclic edge")
    return result


def git(root, *args):
    return subprocess.check_output(
        ["git", "--no-replace-objects", *args],
        cwd=root,
        text=True,
        encoding="utf-8",
    )


def is_app_source(path):
    return (
        path.endswith(".kt") and android_sources.covered_root(path) is not None
    )


def is_termlib_source(path):
    return path.startswith(TERMLIB_KOTLIN) and path.endswith(".kt")


def kotlin_block(source, opening):
    """Return the contents' offsets for a block in comment/literal-blanked code."""
    depth = 1
    for offset in range(opening + 1, len(source)):
        depth += (source[offset] == "{") - (source[offset] == "}")
        if not depth:
            return opening + 1, offset
    raise ValueError(f"{TERMLIB_BUILD}: unclosed upstream source block")


def check_upstream_roots(build):
    """Fail if Gradle's literal source/patch roots diverge from the scanner's."""
    stripped = code(build)
    registrations = list(
        re.finditer(
            r"\btasks\s*\.\s*register\s*<\s*PreparePatchedTermlibSources\s*>\s*\([^)]*\)\s*\{",
            stripped,
        )
    )
    if len(registrations) != 1:
        raise ValueError(
            f"{TERMLIB_BUILD}: expected one upstream preparation task registration"
        )
    start, end = kotlin_block(stripped, registrations[0].end() - 1)
    for property_name, expected in (
        (
            "upstreamDirectory",
            "../../" + TERMLIB + "/" + UPSTREAM_KOTLIN.rstrip("/"),
        ),
        (
            "patchDirectory",
            str(Path(TERMLIB_PATCHES).relative_to("android/termlib")),
        ),
    ):
        setters = list(
            re.finditer(
                rf"\b{property_name}\s*\.\s*set\s*\(", stripped[start:end]
            )
        )
        assignments = list(
            re.finditer(
                rf"\b{property_name}\s*\.\s*set\s*\(\s*"
                r"layout\s*\.\s*projectDirectory\s*\.\s*dir\s*\(([^()]*)\)\s*,?\s*\)",
                stripped[start:end],
            )
        )
        if len(setters) != 1 or len(assignments) != 1:
            raise ValueError(
                f"{TERMLIB_BUILD}: set {property_name} from one literal project directory"
            )
        match = assignments[0]
        value = build[start + match.start(1) : start + match.end(1)].strip()
        if value != json.dumps(expected):
            raise ValueError(
                f"{TERMLIB_BUILD}: {property_name} must match package checker root {expected!r}"
            )


def upstream_sources(root, ref=None):
    """Read the gitlink's Kotlin, with the build's exclusions and ordered patches.

    Never read the submodule's working tree or a generated Gradle output. A
    missing pinned commit or a patch that no longer applies fails the check.
    """
    entry = (
        git(root, "ls-tree", ref, "--", TERMLIB)
        if ref
        else git(root, "ls-files", "-s", "--", TERMLIB)
    )
    if not entry:
        build_exists = (
            git(root, "ls-tree", ref, "--", TERMLIB_BUILD)
            if ref
            else (root / TERMLIB_BUILD).is_file()
        )
        if build_exists:
            raise ValueError(
                f"{TERMLIB_BUILD} requires the pinned {TERMLIB} gitlink"
            )
        return {}
    fields = entry.split()
    if fields[0] != "160000":
        raise ValueError(f"{TERMLIB} must be a pinned submodule")
    pin = fields[2] if ref else fields[1]
    repository = root / TERMLIB
    if not (repository / ".git").exists():
        raise ValueError(
            f"initialize {TERMLIB}; run git submodule update --init --recursive"
        )
    available = subprocess.run(
        ["git", "--no-replace-objects", "cat-file", "-e", pin + "^{commit}"],
        cwd=repository,
        capture_output=True,
        timeout=30,
    )
    if available.returncode:
        raise ValueError(
            f"{TERMLIB} lacks pinned commit {pin}; run git submodule update --init --recursive"
        )

    def source(path):
        return (
            git(root, "show", f"{ref}:{path}")
            if ref
            else (root / path).read_text(encoding="utf-8")
        )

    build = source(TERMLIB_BUILD)
    check_upstream_roots(build)
    paths = git(
        repository,
        "ls-tree",
        "-r",
        "-z",
        "--name-only",
        pin,
        "--",
        UPSTREAM_KOTLIN,
    ).split("\0")
    files = {}
    for path in paths:
        if not path.endswith(".kt"):
            continue
        relative = path.removeprefix(UPSTREAM_KOTLIN)
        if (
            not path.startswith(UPSTREAM_KOTLIN)
            or Path(relative).is_absolute()
            or ".." in Path(relative).parts
        ):
            raise ValueError(
                f"{TERMLIB}@{pin}: invalid upstream Kotlin path: {path}"
            )
        files[relative] = git(repository, "show", f"{pin}:{path}")
    if not files:
        raise ValueError(f"{TERMLIB}@{pin}: no upstream Kotlin sources found")
    with tempfile.TemporaryDirectory(
        prefix="tntmux-package-cycles-"
    ) as temporary:
        scratch = Path(temporary)
        upstream = scratch / "upstream"
        for path, text in files.items():
            target = upstream / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8")
        patches = root / TERMLIB_PATCHES
        if ref:
            patches = scratch / "patches"
            patches.mkdir()
            for path in git(
                root,
                "ls-tree",
                "-r",
                "-z",
                "--name-only",
                ref,
                "--",
                TERMLIB_PATCHES,
            ).split("\0"):
                if path:
                    relative = path.removeprefix(TERMLIB_PATCHES)
                    target = patches / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text(source(path), encoding="utf-8")
        output = scratch / "patched"
        termlib_sources.prepare("kotlin", upstream, patches, output)
        return {
            f"{TERMLIB}/{UPSTREAM_KOTLIN}{path.relative_to(output)}": path.read_text(
                encoding="utf-8"
            )
            for path in output.rglob("*.kt")
        }


def check(root, base):
    import base_ref

    base = base_ref.resolve(base, root).commit
    base = git(root, "rev-parse", "--verify", base + "^{commit}").strip()
    paths = android_sources.source_paths(root)
    unsupported = list(android_sources.unsupported_sources(root, paths))
    if unsupported:
        raise ValueError(
            "invalid or disabled Android source sets: "
            + ", ".join(sorted(unsupported))
        )
    files = {
        path: (root / path).read_text(encoding="utf-8")
        for path in paths
        if is_app_source(path) or is_termlib_source(path)
    }
    files.update(upstream_sources(root))
    edges = graph(files)
    base_paths = set(
        git(root, "ls-tree", "-r", "-z", "--name-only", base).split("\0")
    )
    current, problems = set(), []
    for path, in_scope in (
        (ALLOWANCE, is_app_source),
        (TERMLIB_ALLOWANCE, is_termlib_source),
    ):
        entries = allowance((root / path).read_text(encoding="utf-8"))
        if path in base_paths:
            previous = allowance(git(root, "show", f"{base}:{path}"))
        else:
            sources = {
                p: git(root, "show", f"{base}:{p}")
                for p in base_paths
                if in_scope(p)
            }
            if path == TERMLIB_ALLOWANCE:
                sources.update(upstream_sources(root, base))
            previous = cyclic_edges(graph(sources)) if sources else set()
        if entries - previous:
            problems.append(
                f"{path} may only shrink: " + repr(sorted(entries - previous))
            )
        current.update(entries)
    cycles = cyclic_edges(edges)
    if current - cycles:
        problems.append(
            "remove stale cyclic-edge allowances: "
            + repr(sorted(current - cycles))
        )
    if cycles - current:
        problems.append("unallowed package cycle edges:")
        # All cyclic edges supply the return paths too, making the full cycle
        # visible even when some of its edges still have temporary allowances.
        for edge in sorted(cycles):
            problems.append(
                f"  {edge[0]} -> {edge[1]}"
                + (" (NEW)" if edge not in current else "")
            )
            problems.extend("    " + witness for witness in sorted(edges[edge]))
    if problems:
        raise ValueError("\n".join(problems))
    return len(edges), len(cycles)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--base",
        default=os.environ.get("TNTMUX_PACKAGE_BASE_REF")
        or os.environ.get("TNTMUX_CI_BASE")
        or "origin/main",
    )
    args = parser.parse_args()
    try:
        edges, cycles = check(ROOT, args.base)
    except (
        ValueError,
        OSError,
        subprocess.CalledProcessError,
        subprocess.TimeoutExpired,
    ) as error:
        print(f"package_cycles: {error}", file=sys.stderr)
        return 1
    mode = (
        f"{cycles} temporarily allowed cyclic edges"
        if cycles
        else "strict; no package cycles"
    )
    print(f"package_cycles: OK ({edges} edges, {mode})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
