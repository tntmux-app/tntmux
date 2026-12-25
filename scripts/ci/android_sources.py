"""Conventional source sets for owned Android app and library code."""

import json
from pathlib import Path
import re
import subprocess

APP_KOTLIN = "android/app/src/main/kotlin"
SOURCE_SETS = {"main", "test", "androidTest", "testFixtures"}
# What coverage leaves out, with each reason. The app's coverage report measures every other module.
EXCLUSIONS = json.loads(
    (Path(__file__).resolve().parent / "coverage-exclusions.json").read_text()
)
# The modules coverage leaves out, as directories. The package-cycle check also reads owned termlib sources.
SEPARATE_BUILDS = {
    "android" + module.replace(":", "/")
    for module in EXCLUSIONS["android_modules"]
}
ANDROID_PLUGINS = {
    "com.android.application",
    "com.android.library",
    "tntmux.android-application",
    "tntmux.android-library",
    "tntmux.feature",
}
JUNIT_CASES = {
    "org.junit.Test",
    "kotlin.test.Test",
    "org.junit.experimental.theories.Theory",
}
JUNIT_SHORT_NAMES = {name.rsplit(".", 1)[-1] for name in JUNIT_CASES}


def module_source(path):
    """Return (project directory, source-set-relative parts), or None."""
    parts = Path(path).parts
    if not parts or parts[0] != "android" or "src" not in parts:
        return None
    index = parts.index("src")
    if index < 2:
        return None
    return "/".join(parts[:index]), parts[index + 1 :]


def covered_root(path):
    source = module_source(path)
    if (
        source
        and source[0] not in SEPARATE_BUILDS
        and source[1][:2] == ("main", "kotlin")
    ):
        return source[0] + "/src/main/kotlin"
    return None


def source_paths(root):
    """Tracked or untracked working-tree inputs, with ignored Gradle outputs omitted."""
    paths = subprocess.check_output(
        ["git", "ls-files", "-z", "-co", "--exclude-standard", "--", "android"],
        cwd=root,
        text=True,
        encoding="utf-8",
    )
    return sorted(
        {path for path in paths.split("\0") if path and (root / path).is_file()}
    )


def source_roots(root):
    return sorted(
        {
            directory
            for path in source_paths(root)
            if path.endswith(".kt")
            if (directory := covered_root(path))
        }
    )


def unsupported_source(path):
    file = Path(path)
    if not path.startswith("android/") or file.suffix not in {
        ".kt",
        ".java",
        ".kts",
    }:
        return False
    source = module_source(path)
    if not source:
        return file.name not in {"build.gradle.kts", "settings.gradle.kts"}
    if source[0] == "android/build-logic":
        return False
    parts = source[1]
    return (
        len(parts) < 3
        or parts[0] not in SOURCE_SETS
        or parts[1] != "kotlin"
        or not path.endswith(".kt")
    )


def unsupported_production_source(path):
    """Report source-layout problems that keep production code out of coverage."""
    source = module_source(path)
    if source and source[1]:
        source_set = source[1][0]
        if re.match(
            r"(?:testFixtures|androidTest|test)(?:$|[A-Z])", source_set
        ) or source_set.endswith(("UnitTest", "AndroidTest", "TestFixtures")):
            return False
    return unsupported_source(path)


def junit_case_sources(fixtures, production_declarations):
    """Yield fixture sources that declare JUnit cases."""
    # The package checker uses this module's source inventory.
    from package_cycles import IDENT, NAME, code, normalized

    files, typealiases, owned_annotations = {}, {}, set()
    declarations = re.compile(
        rf"(?P<private>\bprivate\s+)?(?:\btypealias\s+(?P<alias>{IDENT})\s*=\s*(?P<target>{NAME})"
        rf"|\bannotation\s+class\s+(?P<annotation>{IDENT}))|`[^`\n]+`|[{{}}]"
    )
    for path, source in {**production_declarations, **fixtures}.items():
        text = code(source)
        declaration = re.search(rf"(?m)^\s*package\s+({NAME})", text)
        package = normalized(declaration[1]) + "." if declaration else ""
        imports, stars = {}, []
        for name, star, alias in re.findall(
            rf"(?m)^\s*import\s+({NAME})(\s*\.\s*\*)?(?:\s+as\s+({IDENT}))?",
            text,
        ):
            name = normalized(name)
            if star:
                stars.append(name + ".")
            else:
                imports[
                    normalized(alias) if alias else name.rsplit(".", 1)[-1]
                ] = name
        if path in fixtures:
            files[path] = (text, package, imports, stars)
        depth = 0
        for declaration in declarations.finditer(text):
            token = declaration[0]
            if token == "{":
                depth += 1
            elif token == "}":
                depth -= 1
            elif depth == 0:
                scope = path if declaration["private"] else None
                if alias := declaration["alias"]:
                    typealiases[(scope, package + normalized(alias))] = (
                        normalized(declaration["target"]),
                        path,
                        package,
                        imports,
                        stars,
                    )
                elif annotation := declaration["annotation"]:
                    owned_annotations.add(
                        (scope, package + normalized(annotation))
                    )

    junit_cases = {(None, name) for name in JUNIT_CASES}
    declared = junit_cases | typealiases.keys() | owned_annotations

    def symbol(path, qualified):
        local = (path, qualified)
        return local if local in declared else (None, qualified)

    def is_case(name, path, package, imports, stars):
        seen = set()
        name = normalized(name)
        while True:
            if name in imports or "." in name:
                key = symbol(path, imports.get(name, name))
            else:
                key = symbol(path, package + name)
                if key not in declared:
                    matches = {
                        symbol(path, prefix + name) for prefix in stars
                    } & declared
                    if not matches:
                        return name in JUNIT_SHORT_NAMES
                    if len(matches) > 1:
                        return True
                    key = matches.pop()
            if key in junit_cases:
                return True
            if key not in typealiases or key in seen:
                return False
            seen.add(key)
            name, path, package, imports, stars = typealiases[key]

    group_tokens = re.compile(rf"{NAME}|[\[\]()]")
    annotations = re.compile(rf"(?<![\w])@\s*(?:{IDENT}\s*:\s*)?({NAME}|\[)")

    def uses_junit(path, text, package, imports, stars):
        for annotation in annotations.finditer(text):
            if annotation[1] != "[":
                if is_case(annotation[1], path, package, imports, stars):
                    return True
                continue
            depth = 0
            for token in group_tokens.finditer(text, annotation.end()):
                word = token[0]
                if word == "]" and depth == 0:
                    break
                if word in {"(", "["}:
                    depth += 1
                elif word in {")", "]"}:
                    depth -= 1
                elif depth == 0 and is_case(
                    word, path, package, imports, stars
                ):
                    return True
        return False

    yield from (
        path for path, contents in files.items() if uses_junit(path, *contents)
    )


def unsupported_sources(root, paths):
    """Find invalid sets, sets the build doesn't enable, and JUnit tests that fixtures would never run."""
    # Import here because the package checker also uses this source inventory.
    from module_packages import plugin_ids
    from package_cycles import code

    def module_sets(module):
        build_file = root / module / "build.gradle.kts"
        build = (
            build_file.read_text(encoding="utf-8")
            if build_file.is_file()
            else ""
        )
        plugins = plugin_ids(build)
        enabled = set()
        if ANDROID_PLUGINS.intersection(plugins):
            enabled.add("androidTest")
            masked = code(build)
            settings = re.findall(
                r"\btestFixtures\s*\.\s*enable\s*=\s*(\w+)", masked
            )
            settings += re.findall(
                r"\btestFixtures\s*\{\s*enable\s*=\s*(\w+)", masked
            )
            if settings == ["true"]:
                enabled.add("testFixtures")
        if "java-test-fixtures" in plugins:
            enabled.add("testFixtures")
        return enabled

    sets = {}
    fixtures, production_paths = {}, []
    for path in paths:
        if unsupported_source(path):
            yield path
            continue
        source = module_source(path)
        if (
            not source
            or source[0] == "android/build-logic"
            or not path.endswith(".kt")
        ):
            continue
        module, (source_set, *_) = source
        if source_set in {"testFixtures", "androidTest"}:
            if module not in sets:
                sets[module] = module_sets(module)
            if source_set not in sets[module]:
                yield path
                continue
        if source_set == "testFixtures" or (module, source_set) == (
            "android/core/testing",
            "main",
        ):
            fixtures[path] = (root / path).read_text(encoding="utf-8")
        elif source_set == "main":
            production_paths.append(path)
    if fixtures:
        declarations = {}
        for path in production_paths:
            text = (root / path).read_text(encoding="utf-8")
            if "annotation" in text or "typealias" in text:
                declarations[path] = text
        yield from junit_case_sources(fixtures, declarations)
