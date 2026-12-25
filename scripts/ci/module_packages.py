#!/usr/bin/env python3
"""Check owned Kotlin packages against their Gradle modules without running Gradle."""

from itertools import combinations
from pathlib import Path
import re
import sys

from package_cycles import code

ROOT = Path(__file__).resolve().parents[2]
NAME = r"[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*"
# The termlib module's additions sit in other packages until they move to modules of
# their own, and so do their tests. This exception names exact files, by source set, and
# packages, so it cannot permit new misplaced files. Remove each entry when its file moves.
LEGACY_TERMLIB = {
    "main": {
        "com.tntmux.terminal.api": "TerminalKeyboard TerminalScreenView",
        "com.tntmux.terminal.gl": (
            "TerminalFontGeometry TerminalGlAtlas TerminalGlChrome TerminalGlCursorBlink "
            "TerminalGlDamage TerminalGlDesktopView TerminalGlHistory TerminalGlRasterizer "
            "TerminalGlRenderer TerminalGlScene TerminalGlSelection TerminalGlSelectionTouch "
            "TerminalGlTile"
        ),
        "com.tntmux.terminal.termlib": (
            "TerminalCellReads TerminalControlBytes TerminalCursorFollow TerminalImeView "
            "TerminalOutputPacing TerminalRenderWork TerminalScrollOps"
        ),
        "org.slf4j": "LoggerFactory",
    },
    "test": {
        "com.tntmux.terminal.gl": (
            "TerminalGlCoreTest TerminalGlOracle TerminalGlSceneTest TerminalRenderingTest "
            "TerminalRunGlyphs"
        ),
    },
    "testFixtures": {
        "com.tntmux.terminal.termlib": "TerminalTestAccess",
    },
}
LEGACY_FILES = {
    f"src/{source_set}/kotlin/{package.replace('.', '/')}/{name}.kt": package
    for source_set, packages in LEGACY_TERMLIB.items()
    for package, names in packages.items()
    for name in names.split()
}


def modules(root):
    """Only literal includes and conventional project directories are supported."""
    settings = (root / "android/settings.gradle.kts").read_text(
        encoding="utf-8"
    )
    masked = code(settings)
    if re.search(r"\bprojectDir\b|\bincludeFlat\s*\(", masked):
        raise ValueError(
            "module package policy requires conventional project directories"
        )
    projects = []
    for match in re.finditer(r"(?<![\w.])include\s*\(", masked):
        end = masked.find(")", match.end())
        arguments = settings[match.end() : end]
        if end < 0 or not re.fullmatch(
            r'\s*"(?::[A-Za-z_][\w-]*)+"(?:\s*,\s*"(?::[A-Za-z_][\w-]*)+")*\s*,?\s*',
            arguments,
        ):
            raise ValueError(
                "module package policy requires literal Gradle include paths"
            )
        projects.extend(re.findall(r'"([^"]+)"', arguments))
    if not projects or len(projects) != len(set(projects)):
        raise ValueError(
            "module package policy requires distinct included projects"
        )
    buildable_parents = set()
    for project in projects:
        parent = project.rpartition(":")[0]
        while parent:
            directory = root / "android" / parent[1:].replace(":", "/")
            if (directory / "build.gradle.kts").is_file():
                buildable_parents.add(parent)
            parent = parent.rpartition(":")[0]
    return sorted(set(projects) | buildable_parents)


def expected_namespace(project):
    if project == ":app":
        return "com.tntmux"
    return "com.tntmux." + ".".join(project.strip(":").split(":"))


def plugin_ids(build):
    """Return the literal Gradle plugin IDs applied by the script."""
    masked = code(build)
    block = re.search(r"(?m)^\s*plugins\s*\{([^}]*)}", masked)
    if not block:
        return set()
    build = build[block.start(1) : block.end(1)]
    masked = block[1]
    return {
        match[1] or "java-test-fixtures"
        for match in re.finditer(
            r'\bid\s*\(\s*"([^"]+)"\s*\)|`java-test-fixtures`', build
        )
        if re.match(r"id\s*\(|`java-test-fixtures`", masked[match.start() :])
        and not re.match(
            r"\s*\.?\s*apply\s*(?:false\b|\(\s*false\s*\))",
            masked[match.end() :],
        )
    }


def namespace(project, build):
    masked = code(build)
    assignments = list(re.finditer(r"\bnamespace\s*=", masked))
    if assignments:
        if len(assignments) != 1:
            raise ValueError(
                project + ": namespace must have one literal assignment"
            )
        literal = re.match(
            r'\s*"(' + NAME + r')"\s*(?=\n|;|}|$)',
            build[assignments[0].end() :],
        )
        if not literal:
            raise ValueError(
                project + ": namespace must be a literal package name"
            )
        return literal[1]
    # Pure JVM modules have no Android namespace. Their package follows the
    # same module-name convention, rather than being silently excluded.
    if plugin_ids(build).intersection(
        {"org.jetbrains.kotlin.jvm", "tntmux.jvm-library"}
    ):
        return expected_namespace(project)
    raise ValueError(
        project + ": missing Android namespace or Kotlin/JVM plugin"
    )


def source_package(text):
    # A valid file declares its package in the header. Lex only candidate
    # prefixes so large UI/tests do not make this cheap policy check expensive.
    # A candidate inside an unfinished block comment/string is skipped.
    for candidate in re.finditer(
        r"(?m)^[ \t]*package[ \t]+(" + NAME + r")\b", text
    ):
        end = text.find("\n", candidate.end())
        try:
            prefix = code(text[: end if end >= 0 else len(text)])
        except ValueError:
            continue
        if re.match(r"[ \t]*package\b", prefix[candidate.start() :]):
            return candidate[1]
    return ""


def check(root):
    errors, owners = [], []
    for project in modules(root):
        directory = root / "android" / project.strip(":").replace(":", "/")
        build_file = directory / "build.gradle.kts"
        if not build_file.is_file():
            errors.append(project + ": missing build.gradle.kts")
            continue
        try:
            package = namespace(project, build_file.read_text(encoding="utf-8"))
        except ValueError as error:
            errors.append(str(error))
            continue
        owners.append((project, package))
        if project == ":termlib":
            # Reserve packages until their last grandfathered file is removed from the list.
            owners.extend(
                (project, legacy)
                for legacy in sorted(set(LEGACY_FILES.values()))
            )
        expected = (
            "org.connectbot.terminal"
            if project == ":termlib"
            else expected_namespace(project)
        )
        if package != expected:
            errors.append(f"{project}: namespace {package} must be {expected}")
        for language in ("kotlin", "java"):
            for path in sorted(directory.glob(f"src/*/{language}/**/*.kt")):
                declared = source_package(path.read_text(encoding="utf-8"))
                allowed_legacy = (
                    project == ":termlib"
                    and LEGACY_FILES.get(str(path.relative_to(directory)))
                    == declared
                )
                valid = (
                    declared == package
                    or project != ":app"
                    and declared.startswith(package + ".")
                )
                if not valid and not allowed_legacy:
                    errors.append(
                        f"{path.relative_to(root)}: package {declared or '<missing>'} is outside {project} ({package})"
                    )
    for (project, package), (other, other_package) in combinations(
        sorted(owners), 2
    ):
        if project == other:
            continue
        # The composition root owns exactly com.tntmux, while libraries own descendants.
        conflict = package == other_package
        if project != ":app" and other != ":app":
            conflict |= package.startswith(
                other_package + "."
            ) or other_package.startswith(package + ".")
        if conflict:
            errors.append(
                f"module namespaces overlap: {project} ({package}) and {other} ({other_package})"
            )
    return errors


def main():
    try:
        errors = check(ROOT)
    except (OSError, ValueError) as error:
        errors = [str(error)]
    for error in errors:
        print("module_packages: " + error, file=sys.stderr)
    if not errors:
        print("module_packages: OK (module namespaces and Kotlin packages)")
    return int(bool(errors))


if __name__ == "__main__":
    raise SystemExit(main())
