"""Check explicit Kotlin imports and run the pinned Spotless formatter."""

import argparse
from collections import defaultdict
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
from typing import NamedTuple
from zipfile import BadZipFile, ZipFile

import package_cycles
import policy


ROOT = Path(__file__).resolve().parents[2]
EXCLUDED_ROOTS = {"third_party", "vendor", "target", ".ci"}
GRADLE_OUTPUTS = {"build", ".gradle", ".kotlin", ".cxx"}
GRADLE_DESCRIPTORS = (
    "build.gradle.kts",
    "settings.gradle.kts",
    "build.gradle",
    "settings.gradle",
)
IDENT = package_cycles.IDENT
DIRECTIVE = re.compile(
    r"(?:^|(?<=;))[ \t]*(?P<kind>import|package)[ \t]+(?P<path>"
    + package_cycles.NAME
    + r")(?:(?P<wildcard>\s*\.\s*\*)|[ \t]+as[ \t]+(?P<alias>"
    + IDENT
    + r"))?[ \t]*(?=;|$)",
    re.M,
)
TOKENS = re.compile(IDENT + r"|::|\?\.|\?:|\S")
KDOC = re.compile(r"/\*\*.*?\*/", re.S)
KDOC_LINK = re.compile(
    r"(?:\[\s*|@(?:see|sample|throws|exception)[ \t]+)("
    + IDENT
    + r")(?=[\s.\]])"
)
# The compiler can resolve these imported names without a spelled-out call.
IMPLICIT_CALL = re.compile(
    r"unaryPlus|unaryMinus|not|inc|dec|plus|minus|times|div|rem|rangeTo|rangeUntil|contains|get|set|"
    r"invoke|plusAssign|minusAssign|timesAssign|divAssign|remAssign|compareTo|equals|iterator|"
    r"next|hasNext|getValue|setValue|provideDelegate|component[0-9]+"
)


class KotlinSource(NamedTuple):
    text: str
    code: str
    directives: tuple[re.Match, ...]
    tokens: tuple[str, ...]


def owned_kotlin_files(root):
    """Return Git's tracked and non-ignored new Kotlin files outside generated and vendor trees."""
    names = subprocess.check_output(
        [
            "git",
            "ls-files",
            "-z",
            "-co",
            "--exclude-standard",
            "--",
            "*.kt",
            "*.kts",
            "*.gradle",
        ],
        cwd=root,
        text=True,
        timeout=30,
    )
    paths = {PurePosixPath(name) for name in names.split("\0") if name}
    projects = {
        path.parent for path in paths if path.name in GRADLE_DESCRIPTORS
    }
    projects.add(PurePosixPath("."))
    outputs = {
        project / directory
        for project in projects
        for directory in GRADLE_OUTPUTS
    }
    outputs.add(PurePosixPath("android/core/generated"))
    files = []
    for relative in paths:
        if (
            relative.suffix not in {".kt", ".kts"}
            or relative.parts[0] in EXCLUDED_ROOTS
            or not outputs.isdisjoint(relative.parents)
        ):
            continue
        path = root / relative
        if path.is_file() and not path.is_symlink():
            files.append(relative.as_posix())
    return sorted(files)


def uses_full_path(tokens, index, path):
    start = index - len(path) + 1
    return (
        start >= 0
        and (start == 0 or tokens[start - 1] not in {".", "?.", "::"})
        and tokens[start : index + 1] == path
    )


def parse_source(source):
    if source.startswith("#!"):
        _, newline, body = source.partition("\n")
        source = newline + body
    code = package_cycles.code(source)
    return KotlinSource(
        source,
        code,
        tuple(DIRECTIVE.finditer(code)),
        tuple(TOKENS.findall(DIRECTIVE.sub(" ", code))),
    )


def archived_classes(paths, imports, prefix="", *, required=False):
    """Match exact class names in installed platform archives without loading code."""
    remaining = {
        prefix + "/".join(path[::2]) + ".class": path for path in imports
    }
    found = set()
    for file in paths:
        if not remaining and not required:
            break
        try:
            with ZipFile(file) as archive:
                for name in remaining.keys() & archive.namelist():
                    found.add(remaining.pop(name))
        except (OSError, BadZipFile):
            if required:
                raise
    return found


def pinned_android_archive(root):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    catalog = root / policy.CATALOG
    if not sdk or not catalog.is_file():
        return None
    versions, _ = policy.catalog_pins(catalog.read_text(encoding="utf-8"))
    major, minor = (
        versions["android-compile-sdk"],
        versions["android-compile-sdk-minor"],
    )
    return Path(sdk) / "platforms" / f"android-{major}.{minor}" / "android.jar"


def platform_classifiers(
    sources, android_archive, *, require_android_sdk=False
):
    imports = defaultdict(set)
    for source in sources:
        for item in source.directives:
            if item["kind"] == "import" and not item["wildcard"]:
                path = tuple(
                    token.strip("`") for token in TOKENS.findall(item["path"])
                )
                if path[0] in {"android", "java"}:
                    imports[path[0]].add(path)
    jdk = os.environ.get("JAVA_HOME")
    if not jdk and (java := shutil.which("java")):
        jdk = Path(java).resolve().parents[1]
    android = archived_classes(
        [android_archive] if android_archive else (),
        imports["android"],
        required=require_android_sdk,
    )
    java = (
        archived_classes(
            Path(jdk).glob("jmods/*.jmod"), imports["java"], "classes/"
        )
        if jdk
        else set()
    )
    return android | java


def non_extension_symbols(sources, platform_types):
    """Find classifiers and plain functions whose packages contain no matching extension spelling."""
    possible_extensions = defaultdict(set)
    symbols = set(platform_types)
    framework_packages = {path[:-2] for path in platform_types}
    for source in sources:
        package = next(
            (
                item["path"]
                for item in source.directives
                if item["kind"] == "package"
            ),
            "",
        )
        namespace = tuple(token.strip("`") for token in TOKENS.findall(package))
        owned = namespace[:3] == ("com", ".", "tntmux")
        if owned or namespace in framework_packages:
            # Only the last segment of a receiver declaration can name the extension.
            tokens = source.tokens
            spellings = tuple(token.strip("`") for token in tokens)
            for index in range(1, len(tokens)):
                if tokens[index - 1] not in {".", "?."} or followed_by_dot(
                    tokens, index
                ):
                    continue
                name = spellings[index]
                path = (*namespace, ".", name)
                if uses_as_type(tokens, index, path) and uses_full_path(
                    spellings, index, path
                ):
                    continue
                possible_extensions[namespace].add(name)
        if owned:
            depth = 0
            for index, token in enumerate(source.tokens[:-2]):
                if token in {"(", "[", "{"}:
                    depth += 1
                elif token in {")", "]", "}"}:
                    depth -= 1
                elif depth == 0:
                    name, following = source.tokens[index + 1 : index + 3]
                    declares_symbol = (
                        token == "fun"
                        and following == "("
                        or token
                        in {"class", "interface", "object", "typealias"}
                        and (index == 0 or source.tokens[index - 1] != "::")
                    )
                    if declares_symbol and re.fullmatch(IDENT, name):
                        symbols.add((*namespace, ".", name.strip("`")))
    return {
        path
        for path in symbols
        if path[-1] not in possible_extensions[path[:-2]]
    }


def followed_by_dot(tokens, index):
    after = tokens[index + 1 : index + 3]
    return after[:1] in {(".",), ("?.",)} or after == ("?", ".")


def uses_as_type(tokens, index, path):
    start = index - len(path) + 1
    if start <= 0:
        return False
    previous = tokens[start - 1]
    return (
        previous in {":", "as", "is"}
        or tokens[start - 2 : start] == ("as", "?")
        or previous in {"fun", "val", "var"}
        and followed_by_dot(tokens, index)
    )


def import_issues(source, non_extensions=()):
    """Return the lines of wildcard imports and provably redundant qualified imports."""
    if isinstance(source, str):
        source = parse_source(source)
    imports = [item for item in source.directives if item["kind"] == "import"]
    tokens = tuple(token.strip("`") for token in source.tokens)
    uses = defaultdict(list)
    for index, token in enumerate(tokens):
        uses[token].append(index)
    spellings = [
        tuple(token.strip("`") for token in TOKENS.findall(item["path"]))
        for item in imports
    ]
    imported_names = {
        (item["alias"] or path[-1]).strip("`")
        for item, path in zip(imports, spellings)
        if not item["wildcard"]
    }
    documented = {
        link.strip("`")
        for doc in KDOC.findall(source.text)
        for link in KDOC_LINK.findall(doc)
    }
    wildcard, redundant = [], []
    for item, path in zip(imports, spellings):
        line = source.code.count("\n", 0, item.start()) + 1
        if item["wildcard"]:
            wildcard.append(line)
            continue
        name = path[-1]
        qualifier = path[0]
        if (
            len(path) < 3
            or item["alias"]
            or name in documented
            or IMPLICIT_CALL.fullmatch(name)
            or not uses[name]
            or qualifier in imported_names
        ):
            continue
        # Preserve calls on values that shadow a package name.
        if any(
            (index == 0 or tokens[index - 1] not in {".", "?.", "::"})
            and (index + 1 == len(tokens) or tokens[index + 1] != ".")
            for index in uses[qualifier]
        ):
            continue
        # A qualified expression can call an imported extension on a receiver from another file.
        if all(
            uses_full_path(tokens, index, path) for index in uses[name]
        ) and (
            path in non_extensions
            or all(
                uses_as_type(source.tokens, index, path) for index in uses[name]
            )
        ):
            redundant.append(line)
    return wildcard, redundant


def check_imports(root, *, require_android_sdk=False):
    sources = {}
    for name in owned_kotlin_files(root):
        try:
            sources[name] = parse_source(
                (root / name).read_text(encoding="utf-8")
            )
        except ValueError as error:
            print(f"{name}: {error}", file=sys.stderr)
            return 1
    try:
        android_archive = pinned_android_archive(root)
        if require_android_sdk and (
            not android_archive or not android_archive.is_file()
        ):
            raise ValueError(
                "The pinned Android SDK's android.jar is required to check imports"
            )
        platform_types = platform_classifiers(
            sources.values(),
            android_archive,
            require_android_sdk=require_android_sdk,
        )
    except (OSError, BadZipFile, KeyError, ValueError) as error:
        print(error, file=sys.stderr)
        return 1
    non_extensions = non_extension_symbols(sources.values(), platform_types)
    wildcard, redundant = [], []
    for name, source in sources.items():
        stars, qualified = import_issues(source, non_extensions)
        wildcard.extend(f"{name}:{line}" for line in stars)
        redundant.extend(f"{name}:{line}" for line in qualified)
    if wildcard:
        print(
            "Use explicit Kotlin imports in " + ", ".join(wildcard),
            file=sys.stderr,
        )
    if redundant:
        print(
            "Remove imports used only with their fully qualified name in "
            + ", ".join(redundant),
            file=sys.stderr,
        )
    return int(bool(wildcard or redundant))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument(
        "--list-files",
        action="store_true",
        help="print NUL-delimited Kotlin paths for Spotless",
    )
    mode.add_argument(
        "--check-imports",
        action="store_true",
        help="check imports without running Gradle",
    )
    parser.add_argument(
        "--require-android-sdk",
        action="store_true",
        help="require the pinned SDK when checking imports",
    )
    args = parser.parse_args()
    if args.require_android_sdk and not args.check_imports:
        parser.error("--require-android-sdk requires --check-imports")
    if args.list_files:
        sys.stdout.write(
            "".join(name + "\0" for name in owned_kotlin_files(ROOT))
        )
        return 0
    if args.check_imports:
        require_sdk = (
            args.require_android_sdk
            or os.environ.get("GITHUB_ACTIONS") == "true"
        )
        return check_imports(ROOT, require_android_sdk=require_sdk)
    try:
        result = subprocess.run(
            [
                str(ROOT / "android/gradlew"),
                "--no-daemon",
                "--max-workers=1",
                "--console=plain",
                "spotlessCheck",
            ],
            cwd=ROOT,
            check=False,
            timeout=300,
        )
    except subprocess.TimeoutExpired:
        print("Kotlin formatter timed out after five minutes", file=sys.stderr)
        return 1
    return (
        128 - result.returncode if result.returncode < 0 else result.returncode
    )


if __name__ == "__main__":
    raise SystemExit(main())
