"""Check explicit Kotlin imports and run the pinned `ktfmt` formatter."""

import argparse
from collections import defaultdict
import hashlib
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
from typing import NamedTuple
import xml.etree.ElementTree as ET
from zipfile import BadZipFile, ZipFile

import build_cache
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
FORMATTER_CONFIGURATION = "formatterEngine"
FORMATTER_LOCKFILE = "gradle.lockfile"
VERIFICATION_METADATA = "gradle/verification-metadata.xml"
VERIFICATION_NS = "{https://schema.gradle.org/dependency-verification}"
KTFMT_MAIN_CLASS = "org.jetbrains.kotlinx.ktfmt.cli.Main"
KTFMT_MODULE = ("org.jetbrains.kotlinx", "ktfmt")
KTFMT_MAX_HEAP = "-Xmx768m"
MAVEN_PART = re.compile(r"[A-Za-z0-9._-]+")
SHA256_HEX = re.compile(r"[0-9a-f]{64}")
UTF8_BOM = b"\xef\xbb\xbf"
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
    source = (
        source.removeprefix("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    )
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


def check_imports(root, *, require_android_sdk=False, files=None):
    root = Path(root)
    sources = {}
    for name in owned_kotlin_files(root) if files is None else files:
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


class FormatterVerificationError(Exception):
    """Indicates a formatter jar or verification pin failed integrity checks."""


def sha256_file(path):
    """Return the lowercase `SHA-256` hex digest of a file."""
    digest = hashlib.sha256()
    with Path(path).open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def parse_formatter_lockfile(path):
    """Return locked `(group, artifact, version)` entries for `formatterEngine`."""
    try:
        text = Path(path).read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as error:
        raise FormatterVerificationError(
            f"Cannot read {FORMATTER_LOCKFILE}: {error}"
        ) from error
    coordinates = []
    seen = set()
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        coordinate, separator, configurations = line.partition("=")
        if not separator or coordinate == "empty":
            continue
        scopes = {scope.strip() for scope in configurations.split(",")}
        if FORMATTER_CONFIGURATION not in scopes:
            continue
        parts = coordinate.split(":")
        if len(parts) != 3 or any(
            not MAVEN_PART.fullmatch(part) or part in {".", ".."}
            for part in parts
        ):
            raise FormatterVerificationError(
                f"Invalid {FORMATTER_CONFIGURATION} coordinate in "
                f"{FORMATTER_LOCKFILE}: {coordinate}"
            )
        entry = (parts[0], parts[1], parts[2])
        if entry not in seen:
            seen.add(entry)
            coordinates.append(entry)
    return tuple(coordinates)


def parse_verification_metadata(path):
    """Return `{(group, artifact, version, filename): frozenset(sha256)}` pins."""
    try:
        root = ET.parse(path).getroot()
    except (ET.ParseError, OSError) as error:
        raise FormatterVerificationError(
            f"Invalid verification metadata in {VERIFICATION_METADATA}: {error}"
        ) from error
    if root.tag != f"{VERIFICATION_NS}verification-metadata":
        raise FormatterVerificationError(
            f"Unexpected root element in {VERIFICATION_METADATA}: {root.tag}"
        )
    configuration = root.find(f"{VERIFICATION_NS}configuration")
    if (
        configuration is None
        or configuration.findtext(f"{VERIFICATION_NS}verify-metadata") != "true"
        or configuration.find(f"{VERIFICATION_NS}trusted-artifacts") is not None
    ):
        raise FormatterVerificationError(
            "Require SHA-256 verification without trusted-artifacts in "
            + VERIFICATION_METADATA
        )
    digests = {}
    for component in root.findall(
        f"{VERIFICATION_NS}components/{VERIFICATION_NS}component"
    ):
        group = component.get("group")
        name = component.get("name")
        version = component.get("version")
        if not group or not name or not version:
            continue
        for artifact in component.findall(f"{VERIFICATION_NS}artifact"):
            filename = artifact.get("name")
            if not filename:
                continue
            hashes = [
                node.get("value", "")
                for node in artifact.findall(f"{VERIFICATION_NS}sha256")
            ]
            if not hashes or any(
                not SHA256_HEX.fullmatch(value) for value in hashes
            ):
                raise FormatterVerificationError(
                    f"Invalid or missing SHA-256 for {group}:{name}:{version} "
                    f"({filename}) in {VERIFICATION_METADATA}"
                )
            key = (group, name, version, filename)
            digests[key] = digests.get(key, frozenset()) | frozenset(hashes)
    return digests


def candidate_gradle_homes():
    """Return candidate Gradle user homes in priority order without duplicates."""
    candidates = []
    if env_home := os.environ.get("GRADLE_USER_HOME"):
        candidates.append(Path(env_home).expanduser())
    if os.environ.get("GITHUB_ACTIONS") == "true":
        candidates.append(build_cache.ci_gradle_user_home())
    candidates.append(Path.home() / ".gradle")
    homes = []
    seen = set()
    for home in candidates:
        resolved = home.resolve()
        if resolved not in seen:
            seen.add(resolved)
            homes.append(resolved)
    return tuple(homes)


def find_cached_jars(home, group, artifact, version):
    """Return sorted cached jar paths for one coordinate in a Gradle home."""
    version_dir = (
        Path(home)
        / "caches"
        / "modules-2"
        / "files-2.1"
        / group
        / artifact
        / version
    )
    if not version_dir.is_dir():
        return ()
    jar_name = f"{artifact}-{version}.jar"
    try:
        entries = sorted(version_dir.iterdir())
    except OSError:
        return ()
    matches = []
    for entry in entries:
        if not entry.is_dir():
            continue
        candidate = entry / jar_name
        if candidate.is_file():
            matches.append(candidate)
    return tuple(matches)


def resolve_verified_formatter_jars(root, gradle_homes=None):
    """Locate and verify every locked `formatterEngine` jar against metadata.

    Returns a tuple of verified jar paths when every locked jar is cached and
    verified, or `None` when jars are missing from cache so callers fall back to
    Gradle. Raises `FormatterVerificationError` on any `SHA-256` mismatch or
    invalid verification record.
    """
    root = Path(root)
    lockfile = root / FORMATTER_LOCKFILE
    metadata = root / VERIFICATION_METADATA
    if not lockfile.is_file() or not metadata.is_file():
        return None
    coordinates = parse_formatter_lockfile(lockfile)
    if not coordinates or not any(
        (group, artifact) == KTFMT_MODULE for group, artifact, _ in coordinates
    ):
        return None
    digests = parse_verification_metadata(metadata)
    homes = (
        candidate_gradle_homes()
        if gradle_homes is None
        else tuple(Path(home) for home in gradle_homes)
    )
    verified = []
    missing = False
    for group, artifact, version in coordinates:
        jar_name = f"{artifact}-{version}.jar"
        expected = digests.get((group, artifact, version, jar_name))
        found = ()
        for home in homes:
            found = find_cached_jars(home, group, artifact, version)
            if found:
                break
        if not found:
            missing = True
            continue
        if not expected:
            raise FormatterVerificationError(
                f"Missing SHA-256 pin for {group}:{artifact}:{version} "
                f"({jar_name}) in {VERIFICATION_METADATA}"
            )
        for candidate in found:
            try:
                actual = sha256_file(candidate)
            except OSError as error:
                raise FormatterVerificationError(
                    f"Cannot read {jar_name} at {candidate}: {error}"
                ) from error
            if actual not in expected:
                expected_text = ", ".join(sorted(expected))
                raise FormatterVerificationError(
                    f"SHA-256 mismatch for {group}:{artifact}:{version} "
                    f"({jar_name}) at {candidate}: "
                    f"expected {expected_text}, got {actual}"
                )
        verified.append(found[0])
    if missing:
        return None
    return tuple(verified)


def find_java():
    """Return the `java` executable from `JAVA_HOME` or `PATH`, or `None`."""
    if java_home := os.environ.get("JAVA_HOME"):
        candidate = Path(java_home) / "bin" / "java"
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return shutil.which("java")


def raw_format_violations(root, files):
    """Return owned files with `CR` bytes or a leading `UTF-8` `BOM`."""
    root = Path(root)
    violations = []
    for name in files:
        raw = (root / name).read_bytes()
        if raw.startswith(UTF8_BOM) or b"\r" in raw:
            violations.append(name)
    return violations


def run_direct_ktfmt(root, java, jars, files):
    """Run the verified `ktfmt` command-line tool directly on owned Kotlin files."""
    if not files:
        return 0
    try:
        raw_violations = raw_format_violations(root, files)
    except OSError as error:
        print(f"Cannot read Kotlin source: {error}", file=sys.stderr)
        return 1
    file_args = [
        f"./{name}" if name.startswith(("-", "@")) else name for name in files
    ]
    command = [
        java,
        KTFMT_MAX_HEAP,
        "-cp",
        os.pathsep.join(str(jar) for jar in jars),
        KTFMT_MAIN_CLASS,
        "--kotlinlang-style",
        "--dry-run",
        "--set-exit-if-changed",
        *file_args,
    ]
    try:
        result = subprocess.run(
            command,
            cwd=root,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
            timeout=300,
        )
    except subprocess.TimeoutExpired:
        print("Kotlin formatter timed out after five minutes", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"Cannot run Kotlin formatter: {error}", file=sys.stderr)
        return 1
    if result.returncode == 0 and not raw_violations:
        return 0
    if result.stderr:
        sys.stderr.write(result.stderr)
        if not result.stderr.endswith("\n"):
            sys.stderr.write("\n")
    unformatted = sorted(
        {
            *raw_violations,
            *(
                line.removeprefix("./")
                for line in result.stdout.splitlines()
                if line
            ),
        }
    )
    if result.returncode == 0:
        code = 1
    elif result.returncode < 0:
        code = 128 - result.returncode
    else:
        code = result.returncode
    if unformatted:
        print(
            "Kotlin files need formatting:\n"
            + "\n".join(f"  {path}" for path in unformatted)
            + "\nRun 'android/gradlew spotlessApply' to format them.",
            file=sys.stderr,
        )
    elif not result.stderr:
        print(
            f"Kotlin formatter failed with exit code {code}",
            file=sys.stderr,
        )
    return code


def run_gradle_spotless_check(root):
    """Run Gradle `spotlessCheck` when direct `ktfmt` execution is unavailable."""
    try:
        result = subprocess.run(
            [
                str(Path(root) / "android/gradlew"),
                "--no-daemon",
                "--max-workers=1",
                "--console=plain",
                "spotlessCheck",
            ],
            cwd=root,
            check=False,
            timeout=300,
        )
    except subprocess.TimeoutExpired:
        print("Kotlin formatter timed out after five minutes", file=sys.stderr)
        return 1
    return (
        128 - result.returncode if result.returncode < 0 else result.returncode
    )


def check_format(root, *, require_android_sdk=False):
    """Check explicit Kotlin imports and formatting."""
    root = Path(root)
    files = owned_kotlin_files(root)
    import_status = check_imports(
        root, require_android_sdk=require_android_sdk, files=files
    )
    if import_status != 0:
        return import_status
    try:
        jars = resolve_verified_formatter_jars(root)
    except FormatterVerificationError as error:
        print(error, file=sys.stderr)
        return 1
    java = find_java()
    if jars is not None and java is not None:
        return run_direct_ktfmt(root, java, jars, files)
    return run_gradle_spotless_check(root)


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
    require_sdk = (
        args.require_android_sdk or os.environ.get("GITHUB_ACTIONS") == "true"
    )
    if args.check_imports:
        return check_imports(ROOT, require_android_sdk=require_sdk)
    return check_format(ROOT, require_android_sdk=require_sdk)


if __name__ == "__main__":
    raise SystemExit(main())
