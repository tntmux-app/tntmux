#!/usr/bin/env python3
"""Check Android build conventions, dependency pins and coverage isolation."""

import ast
import fnmatch
import functools
from pathlib import Path
import pkgutil
import posixpath
import re
import subprocess
import sys
import sysconfig
import xml.etree.ElementTree as ET
import zipfile

import android_sources
import module_packages
from package_cycles import code


@functools.lru_cache(maxsize=None)
def standard_library():
    """The standard library's module names: Python 3.10's list, or on macOS's own 3.9 its library directory's, with the
    3.11 module the tools use."""
    if hasattr(sys, "stdlib_module_names"):
        return frozenset(sys.stdlib_module_names)
    library = sysconfig.get_paths()["stdlib"]
    found = {
        module.name
        for module in pkgutil.iter_modules([library, library + "/lib-dynload"])
    }
    return frozenset(sys.builtin_module_names) | found | {"tomllib"}


COVERAGE_FLAGS = ("enableUnitTestCoverage", "enableAndroidTestCoverage")
BUILD_LOGIC = "android/build-logic/src/main/java/com/tntmux/buildlogic"
COVERAGE_PLUGIN = f"{BUILD_LOGIC}/CoveragePlugin.java"
MODULE_CONVENTIONS = f"{BUILD_LOGIC}/ModuleConventions.java"
ROBOLECTRIC_PLUGIN = f"{BUILD_LOGIC}/RobolectricPlugin.java"
CATALOG = "android/gradle/libs.versions.toml"
ANDROID_SETTINGS = "android/settings.gradle.kts"
FFI_INPUTS = "android/ffi/rust-library.properties"
DEPENDENCY_ANALYSIS_POLICY = "android/gradle/dependency-analysis-policy.gradle"
DEPENDENCY_ANALYSIS_FIXTURE = (
    "android/build-logic/src/test/fixtures/dependency-analysis/build.gradle.kts"
)
JVM_ROBOLECTRIC_FIXTURE = (
    "android/build-logic/src/test/fixtures/jvm-robolectric"
)
JVM_ROBOLECTRIC_SETTINGS = f"{JVM_ROBOLECTRIC_FIXTURE}/settings.gradle.kts"
TEST_FIXTURE_BUILD = "android/core/testing/build.gradle.kts"
TEST_FIXTURE_LOCK = "android/core/testing/gradle.lockfile"
COVERAGE_TOKEN = re.compile(
    r"[{}]|\b(?:(?:enable|setEnable)(?:Unit|Android)TestCoverage|(?:setT|t)estCoverageEnabled)\b"
)
CATALOG_ALIAS = r"[A-Za-z][\w-]*"
EXACT_VERSION = r"[0-9]+(?:[.][0-9]+)*(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?"
PINNED_LIBRARY = re.compile(
    r"(" + CATALOG_ALIAS + r')\s*=\s*\{\s*module\s*=\s*"([\w.-]+:[\w.-]+)"'
    r'(?:,\s*version\.ref\s*=\s*"(' + CATALOG_ALIAS + r')")?\s*\}'
)
PINNED_PLUGIN = re.compile(
    CATALOG_ALIAS + r'\s*=\s*\{\s*id\s*=\s*"[\w.-]+",\s*'
    r'version\.ref\s*=\s*"(' + CATALOG_ALIAS + r')"\s*\}'
)
CATALOG_SECTIONS = {"[versions]", "[libraries]", "[plugins]"}
JAVA_DEPENDENCY_CALL = re.compile(
    r"\bgetDependencies\s*\(\s*\)\s*\.\s*(?P<constraints>getConstraints\s*\(\s*\)\s*\.\s*)?"
    r"(?:add|addProvider)\s*\("
)
JAVA_CATALOG_DEPENDENCY = re.compile(
    r'ModuleConventions\s*\.\s*library\s*\(\s*project\s*,\s*(?:"([\w.-]+)"|alias)\s*\)'
    r"(?:\s*\.\s*get\s*\(\s*\))?\s*\)"
)
JAVA_CONSTRAINT_LIST = re.compile(
    r"\bList\s*\.\s*of\s*\(([^()]*)\)\s*\.\s*forEach\s*\(\s*alias\s*->\s*project\s*\.\s*$"
)
MAVEN_INTERPOLATION = r"\$(?:[A-Za-z_]\w*|\{[^}\r\n]*\})"
MAVEN_COMPONENT = (
    rf"(?:\w|{MAVEN_INTERPOLATION})(?:[\w.-]|{MAVEN_INTERPOLATION})*"
)
MAVEN_NAME = r"\w[\w.-]*"
MAVEN_SEPARATOR = r"(?::|\\u+003[aA])"
MAVEN_LITERAL = re.compile(
    rf'''(?P<quote>"""|["'])(?:{MAVEN_COMPONENT}{MAVEN_SEPARATOR}{MAVEN_COMPONENT}{MAVEN_SEPARATOR}'''
    rf"|{MAVEN_NAME}{MAVEN_SEPARATOR}{MAVEN_NAME}(?P=quote))"
)
UNSUPPORTED_DEPENDENCY_APIS = re.compile(
    r"\b(?:getDependencyFactory|dependencyFactory|withDependencies|defaultDependencies)\b"
)
RESOLUTION_OVERRIDE = re.compile(
    r"\b(?:resolutionStrategy|getResolutionStrategy|eachDependency|eachPlugin|useVersion|useTarget|useModule"
    r"|force|setForcedModules|forcedModules|dependencySubstitution|getDependencySubstitution)\b"
)
COMPONENT_METADATA = re.compile(
    r"\b(?:getComponents|withDependencyConstraints)\b|\bcomponents`?\s*[({]"
)
VERSION_CATALOG = re.compile(r"\b(?:versionCatalogs|getVersionCatalogs)\b")
CATALOG_IMPORT = re.compile(
    r"\s*create\s*\((?P<alias>\s*)\)\s*\{\s*from\s*\(\s*files\s*\((?P<path>\s*)\)\s*\)\s*\}\s*"
)
GRADLE_LIBRARY_ACCESS = re.compile(r"\blibs(?:\s*\.\s*[A-Za-z]\w*)+")
GRADLE_LIBRARY_ARGUMENT = (
    r"libs((?:\s*\.\s*[A-Za-z]\w*)+)(?:\s*\.\s*(?:asProvider|get)\s*\(\s*\))?"
)
GRADLE_PROJECT_PATH = r'"(?::[\w-]+)+"'
GRADLE_PROJECT_ARGUMENT = rf"project\s*\(\s*{GRADLE_PROJECT_PATH}\s*,?\s*\)"
GRADLE_PROJECT_ADDITION = (
    rf"\s*\.\s*add\s*\(\s*project\.dependencies\.project\s*\("
    rf'\s*mapOf\s*\(\s*"path"\s+to\s+{GRADLE_PROJECT_PATH}\s*\)\s*\)\s*\)'
)
GRADLE_AGGREGATE_ARGUMENT = (
    r"hostCoverage(?:Class|Probe)Inputs\.name\s*,\s*"
    r'project\s*\(\s*path\s*=\s*path\s*,\s*configuration\s*=\s*"hostCoverage(?:Classes|Probes)"\s*,?\s*\)'
)
KOTLIN_PLUGIN_MODULE = (
    '"org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}"'
)
KOTLIN_PLUGIN_REDIRECT = f"""resolutionStrategy.eachPlugin {{
        if (requested.id.id == "org.jetbrains.kotlin.jvm" && requested.version != null) {{
            useModule({KOTLIN_PLUGIN_MODULE})
        }}
    }}"""
KOTLIN_FIXTURE_CLASSPATH = """buildscript {
    val kotlinVersion =
        project.extensions
            .getByType<VersionCatalogsExtension>()
            .named("libs")
            .findVersion("kotlin")
            .orElseThrow()
            .requiredVersion
    configurations.classpath {
        resolutionStrategy {
            activateDependencyLocking()
            eachDependency {
                if (
                    requested.group == "org.jetbrains.kotlin" &&
                        requested.name in
                            setOf(
                                "kotlin-bom",
                                "kotlin-gradle-plugin",
                                "kotlin-reflect",
                                "kotlin-stdlib",
                                "kotlin-stdlib-jdk7",
                                "kotlin-stdlib-jdk8",
                            )
                ) {
                    useVersion(kotlinVersion)
                }
            }
        }
    }
}"""
KOTLIN_ANALYSIS_CLASSPATH = """buildscript {
    val kotlinVersion =
        project.extensions
            .getByType<VersionCatalogsExtension>()
            .named("libs")
            .findVersion("kotlin")
            .orElseThrow()
            .requiredVersion
    // The Gradle plugins share one Kotlin runtime. The analyzer reads bytecode in its own worker.
    configurations.classpath {
        resolutionStrategy {
            activateDependencyLocking()
            eachDependency {
                if (
                    requested.group == "org.jetbrains.kotlin" &&
                        requested.name in
                            setOf(
                                "kotlin-bom",
                                "kotlin-reflect",
                                "kotlin-stdlib",
                                "kotlin-stdlib-jdk7",
                                "kotlin-stdlib-jdk8",
                            )
                ) {
                    useVersion(kotlinVersion)
                }
            }
        }
    }
}"""
REVIEWED_RESOLUTION_RULES = {
    "build.gradle.kts": "buildscript { configurations.classpath { resolutionStrategy.activateDependencyLocking() } }",
    ANDROID_SETTINGS: KOTLIN_PLUGIN_REDIRECT,
    JVM_ROBOLECTRIC_SETTINGS: KOTLIN_PLUGIN_REDIRECT,
    f"{JVM_ROBOLECTRIC_FIXTURE}/build.gradle.kts": KOTLIN_FIXTURE_CLASSPATH,
    "android/build-logic/src/test/fixtures/binding-consumers/build.gradle.kts": KOTLIN_FIXTURE_CLASSPATH,
    "android/build.gradle.kts": KOTLIN_ANALYSIS_CLASSPATH,
    "android/build-logic/src/test/fixtures/dependency-analysis/build.gradle.kts": KOTLIN_FIXTURE_CLASSPATH,
}
TEST_TOOL_GROUPS = {"org.jacoco", "org.robolectric"}
HOST_TEST_DECLARATION = re.compile(
    r"test(?:Debug|Release|Coverage)?(?:Implementation|CompileOnly|RuntimeOnly)"
)
ROBOLECTRIC_FIXTURE_CLASSPATH = re.compile(
    r"(?:analysis|debug|release)TestFixtures(?:Compile|LintChecks)Classpath"
)
JVM_CONVENTION = "tntmux.jvm-library"
MODULE_CONVENTIONS_IDS = {
    "tntmux.android-application",
    "tntmux.android-library",
    "tntmux.feature",
    JVM_CONVENTION,
}
COVERAGE_CONVENTIONS = {
    "tntmux.android-application",
    "tntmux.feature",
    "tntmux.coverage",
    JVM_CONVENTION,
}


def exact_version(value):
    return re.fullmatch(
        EXACT_VERSION, value
    ) is not None and not value.lower().endswith("-snapshot")


def catalog_alias(name):
    """Return the dotted accessor Gradle generates for a catalog alias."""
    return re.sub(r"[-_]", ".", name)


def catalog_pins(text):
    """Return exact version pins and library accessors by name."""
    versions, libraries, uses, seen = {}, {}, [], set()
    section = ""
    for line in text.splitlines():
        line = line.partition("#")[0].strip()
        if not line:
            continue
        if line.startswith("["):
            if line not in CATALOG_SECTIONS or line in seen:
                raise ValueError(
                    "unrecognized or repeated Gradle catalog section: " + line
                )
            section = line
            seen.add(line)
        elif section == "[versions]":
            match = re.fullmatch(
                r"(" + CATALOG_ALIAS + r')\s*=\s*"([^"]+)"', line
            )
            if (
                match is None
                or match[1] in versions
                or not exact_version(match[2])
            ):
                raise ValueError(
                    "Gradle catalog needs distinct aliases with exact versions: "
                    + line
                )
            versions[match[1]] = match[2]
        elif section == "[libraries]":
            match = PINNED_LIBRARY.fullmatch(line)
            if match is None or (
                not match[3] and not match[2].startswith("androidx.compose.")
            ):
                raise ValueError(
                    "Gradle catalog libraries must reference an exact version alias: "
                    + line
                )
            if match[2].startswith("org.jacoco:") and match[3] != "jacoco":
                raise ValueError(
                    "Gradle catalog JaCoCo libraries must use the shared JaCoCo pin: "
                    + line
                )
            alias = catalog_alias(match[1])
            if alias in libraries:
                raise ValueError(
                    "Gradle catalog library accessors must be distinct: "
                    + match[1]
                )
            libraries[alias] = match[2]
            if match[3]:
                uses.append(match[3])
        elif section == "[plugins]":
            match = PINNED_PLUGIN.fullmatch(line)
            if match is None:
                raise ValueError(
                    "Gradle catalog plugins must reference an exact version alias: "
                    + line
                )
            uses.append(match[1])
        else:
            raise ValueError(
                "declare the Gradle catalog section before its entries"
            )
    if missing := sorted(set(uses) - versions.keys()):
        raise ValueError(
            "Gradle catalog version aliases missing: " + ", ".join(missing)
        )
    return versions, libraries


def check_test_dependency(module, scope, name, robolectric):
    group = module.partition(":")[0]
    if group not in TEST_TOOL_GROUPS:
        return
    if group == "org.jacoco" and (
        scope == "coverageTools"
        or (name == COVERAGE_PLUGIN and scope in {"jacocoAgent", "jacocoAnt"})
    ):
        return
    if (
        group == "org.robolectric"
        and name == ROBOLECTRIC_PLUGIN
        and scope == "robolectricSdk"
    ):
        return
    if not HOST_TEST_DECLARATION.fullmatch(scope):
        raise ValueError(
            "Coverage/local UI test runtimes are forbidden in production dependencies: "
            + name
        )
    if group == "org.robolectric" and not robolectric:
        raise ValueError(
            "local UI coverage requires verified offline SDKs from tntmux.robolectric: "
            + name
        )


def check_maven_literals(text, masked, name):
    """Reject Maven coordinates even outside dependency handler calls."""
    for literal in MAVEN_LITERAL.finditer(text):
        try:
            code(text[: literal.start()])
        except ValueError:
            # The quote is inside a comment or string.
            continue
        # Redirect the Kotlin/JVM plugin request without changing its catalog version.
        if (
            name in {ANDROID_SETTINGS, JVM_ROBOLECTRIC_SETTINGS}
            and text.startswith(KOTLIN_PLUGIN_MODULE, literal.start())
            and re.search(r"\buseModule\s*\(\s*$", masked[: literal.start()])
        ):
            continue
        raise ValueError(
            "use the pinned Gradle catalog for Maven coordinates in " + name
        )


def check_resolution_overrides(text, masked, name):
    """Allows only named resolution rules that preserve catalog pins."""
    # Settings expose the metadata handler as a property as well as a block.
    settings = Path(name).name in {"settings.gradle", "settings.gradle.kts"}
    if COMPONENT_METADATA.search(masked) or (
        settings and re.search(r"\bcomponents\b", masked)
    ):
        raise ValueError(
            "Gradle component metadata rules bypass the pinned catalog in "
            + name
        )
    if rule := REVIEWED_RESOLUTION_RULES.get(name):
        start = text.find(rule)
        end = start + len(rule)
        if start >= 0 and masked[start:end] == code(rule):
            masked = masked[:start] + " " * len(rule) + masked[end:]
    if RESOLUTION_OVERRIDE.search(masked):
        raise ValueError(
            "Gradle resolution overrides bypass the pinned catalog in " + name
        )


def check_convention_dependencies(text, masked, name, libraries):
    """Check the dependency declarations made by the Java convention plugins."""
    if UNSUPPORTED_DEPENDENCY_APIS.search(masked):
        raise ValueError(
            "use the pinned Gradle catalog and inline dependency declarations in "
            + name
        )
    for access in re.finditer(r"\bgetDependencies\b", masked):
        call = JAVA_DEPENDENCY_CALL.match(masked, access.start())
        if call is None:
            before, after = masked[: access.start()], masked[access.end() :]
            # Configuration observers and resolution-result iteration inspect existing edges.
            if re.search(r"\bconfiguration\s*\.\s*$", before) and re.match(
                r"\s*\(\s*\)\s*\.\s*withType\(ProjectDependency\.class\)\s*\.\s*all\(",
                after,
            ):
                continue
            if re.search(
                r"\bfor\s*\(\s*(?:var|DependencyResult)\s+\w+\s*:\s*component\s*\.\s*$",
                before,
            ) and re.match(r"\s*\(\s*\)\s*\)", after):
                continue
            if name == ROBOLECTRIC_PLUGIN and re.match(
                r"\s*\(\s*\)\s*\.\s*registerTransform\(AarClassesJar\.class,",
                after,
            ):
                continue
            raise ValueError(
                "declare Gradle dependencies inline through getDependencies().add: "
                + name
            )
        arguments = text[call.end() :]
        scope = re.match(r'\s*"([\w-]+)"\s*,\s*', arguments)
        if scope is None:
            raise ValueError(
                "use a literal dependency configuration in " + name
            )
        notation = arguments[scope.end() :]
        if (
            name == ROBOLECTRIC_PLUGIN
            and scope[1] == "testCompileOnly"
            and re.match(r"stubs\s*\)", notation)
        ):
            # The provisioned SDK supplies the JVM compiler's Android stubs.
            continue
        catalog = JAVA_CATALOG_DEPENDENCY.match(notation)
        aliases = []
        if catalog and catalog[1]:
            aliases = [catalog[1]]
        elif catalog and call["constraints"]:
            # The Compose convention iterates an inline literal list.
            literals = JAVA_CONSTRAINT_LIST.search(masked[: access.start()])
            if literals:
                names = text[literals.start(1) : literals.end(1)]
                if re.fullmatch(r'\s*"[\w.-]+"(?:\s*,\s*"[\w.-]+")*\s*', names):
                    aliases = re.findall(r'"([\w.-]+)"', names)
        if not aliases:
            raise ValueError("use a Gradle catalog alias in " + name)
        for alias in aliases:
            module = libraries.get(catalog_alias(alias))
            if module is None:
                raise ValueError(
                    f"unknown Gradle catalog library {alias!r} in {name}"
                )
            check_test_dependency(
                module, scope[1], name, name == ROBOLECTRIC_PLUGIN
            )


def closing_delimiter(masked, start, opening, closing):
    """Find a closing delimiter after its matching opener in masked source."""
    depth = 1
    for index in range(start, len(masked)):
        depth += (masked[index] == opening) - (masked[index] == closing)
        if not depth:
            return index
    raise ValueError("unclosed Gradle dependency declaration")


def check_catalog_imports(text, masked, name):
    """Requires versionCatalogs to import the shared catalog without overrides."""
    for access in VERSION_CATALOG.finditer(masked):
        block = re.match(r"\s*\{", masked[access.end() :])
        if block:
            start = access.end() + block.end()
            end = closing_delimiter(masked, start, "{", "}")
            declaration = CATALOG_IMPORT.fullmatch(masked, start, end)
            if (
                declaration
                and text[
                    declaration.start("alias") : declaration.end("alias")
                ].strip()
                == '"libs"'
            ):
                source = text[
                    declaration.start("path") : declaration.end("path")
                ].strip()
                relative = re.fullmatch(r'"([\w./-]+)"', source)
                if (
                    relative
                    and posixpath.normpath(
                        posixpath.join(posixpath.dirname(name), relative[1])
                    )
                    == CATALOG
                ):
                    continue
        raise ValueError(
            "versionCatalogs must import the shared pinned Gradle catalog in "
            + name
        )


def check_plugin_versions(masked, name):
    """Requires plugins with versions to use catalog aliases."""
    for block in re.finditer(r"\bplugins`?\s*\{", masked):
        end = closing_delimiter(masked, block.end(), "{", "}")
        if re.search(r"\bversion\b", masked[block.end() : end]):
            raise ValueError(
                "use a pinned catalog alias for Gradle plugin versions in "
                + name
            )


def check_gradle_dependency_blocks(text, masked, name, libraries):
    """Allow only direct catalog and project references in dependency declarations."""
    error = (
        "use the pinned Gradle catalog and inline dependency declarations in "
        + name
    )
    checked_until = 0
    for access in re.finditer(r"\bdependencies\b", masked):
        if access.start() < checked_until:
            continue
        block = re.match(r"\s*\{", masked[access.end() :])
        if not block:
            # A lazily configured dependency set can add a named local project.
            project = re.match(GRADLE_PROJECT_ADDITION, text[access.end() :])
            if project:
                checked_until = access.end() + project.end()
                continue
            raise ValueError(error)
        start = access.end() + block.end()
        end = closing_delimiter(masked, start, "{", "}")
        checked_until = end + 1
        while start < end:
            start += re.match(r"[\s};]*", masked[start:end]).end()
            if start == end:
                break
            nested = re.match(r"constraints\s*\{", masked[start:end])
            if not nested and name == "android/build.gradle.kts":
                nested = re.match(
                    r"for\s*\(path\s+in\s+coverageModules\)\s*\{",
                    masked[start:end],
                )
            if nested:
                start += nested.end()
                continue
            declaration = re.match(r"(\w+)\s*\(", masked[start:end])
            if not declaration:
                raise ValueError(error)
            arguments = start + declaration.end()
            closing = closing_delimiter(masked, arguments, "(", ")")
            notation = (
                text[arguments:closing].strip().removesuffix(",").rstrip()
            )
            start = closing + 1
            if declaration[1] == "add":
                if name == "android/build.gradle.kts" and re.fullmatch(
                    GRADLE_AGGREGATE_ARGUMENT, notation
                ):
                    continue
                if re.fullmatch(
                    rf"\w+\.name\s*,\s*{GRADLE_PROJECT_ARGUMENT}", notation
                ):
                    continue
                scope = re.fullmatch(r'"[\w-]+"\s*,\s*(.+)', notation, re.S)
                if not scope:
                    raise ValueError(error)
                notation = scope[1]
            if re.fullmatch(GRADLE_PROJECT_ARGUMENT, notation) or re.fullmatch(
                rf"testFixtures\s*\(\s*{GRADLE_PROJECT_ARGUMENT}\s*\)", notation
            ):
                continue
            for argument in (
                GRADLE_LIBRARY_ARGUMENT,
                rf"platform\s*\(\s*{GRADLE_LIBRARY_ARGUMENT}\s*\)",
                rf'variantOf\s*\(\s*{GRADLE_LIBRARY_ARGUMENT}\s*\)\s*\{{\s*artifactType\("aar"\)\s*\}}',
            ):
                library = re.fullmatch(argument, notation)
                if library and re.sub(r"\s+", "", library[1])[1:] in libraries:
                    break
            else:
                raise ValueError(error)
            if no_transitives := re.match(
                r"\s*\{\s*isTransitive\s*=\s*false\s*\}", text[start:end]
            ):
                start += no_transitives.end()


def check_gradle_dependencies(text, masked, name, libraries, robolectric):
    """Check Gradle dependencies and report a compile-only fixture declaration."""
    if UNSUPPORTED_DEPENDENCY_APIS.search(masked) or re.search(
        r"\bgetDependencies\s*\(\s*\)", masked
    ):
        raise ValueError(
            "use the pinned Gradle catalog and inline dependency declarations in "
            + name
        )
    fixture_robolectric = False
    for access in GRADLE_LIBRARY_ACCESS.finditer(masked):
        alias = re.sub(r"\s+", "", access[0]).removeprefix("libs.")
        module = libraries.get(alias) or libraries.get(
            alias.removesuffix(".asProvider").removesuffix(".get"), ""
        )
        if module.partition(":")[0] not in TEST_TOOL_GROUPS:
            continue
        declaration = re.search(r"\b(\w+)\s*\(\s*$", masked[: access.start()])
        scope = declaration[1] if declaration else ""
        if (
            name == TEST_FIXTURE_BUILD
            and scope == "testFixturesCompileOnly"
            and module == "org.robolectric:robolectric"
        ):
            fixture_robolectric = True
        else:
            check_test_dependency(module, scope, name, robolectric)
    check_gradle_dependency_blocks(text, masked, name, libraries)
    return fixture_robolectric


def code_count(text, masked, snippet):
    """Count exact statements outside comments and string contents."""
    token = code(snippet)
    return sum(
        masked[match.start() : match.end()] == token
        for match in re.finditer(re.escape(snippet), text)
    )


def check_dependency_analysis_policy(root, gradle_scripts):
    """Keep the production analyzer and its fixture on one set of fatal rules."""
    shared = (root / DEPENDENCY_ANALYSIS_POLICY).read_text()
    expected = """
dependencyAnalysis {
    issues {
        all {
            onUnusedDependencies { severity('fail') }
            onIncorrectConfiguration { severity('fail') exclude(':ffi') }
            onUsedTransitiveDependencies { severity('fail') }
        }
    }
}"""
    masked_shared = code(shared)
    if (
        "".join(masked_shared.split()) != "".join(code(expected).split())
        or code_count(shared, masked_shared, "severity('fail')") != 3
        or code_count(shared, masked_shared, "exclude(':ffi')") != 1
    ):
        raise ValueError(
            "the shared dependency analysis policy must fail on unused, incorrectly scoped, "
            "and undeclared dependencies"
        )
    handler = r"\b(?:onAny|onUnusedDependencies|onIncorrectConfiguration|onUsedTransitiveDependencies)\b"
    callers = {
        "android/build.gradle.kts": "gradle/",
        DEPENDENCY_ANALYSIS_FIXTURE: "../../../../../gradle/",
    }
    for name in sorted(set(gradle_scripts) | callers.keys()):
        if (
            not name.startswith("android/")
            or name == DEPENDENCY_ANALYSIS_POLICY
        ):
            continue
        script = (root / name).read_text()
        masked = code(script)
        if name in callers:
            for policy_file in (
                "dependency-analysis-policy.gradle",
                "compile-only-dependencies.gradle",
            ):
                statement = f'apply(from = "{callers[name]}{policy_file}")'
                if code_count(script, masked, statement) != 1:
                    raise ValueError(
                        f"{name} must apply the shared dependency analysis policy in {policy_file}"
                    )
        if re.search(handler, masked):
            raise ValueError(
                f"configure dependency analysis issues in the shared policy only: {name}"
            )


def coverage_flags(text, name):
    """Only configure coverage directly on the named coverage build type."""
    enabled = dict.fromkeys(COVERAGE_FLAGS, 0)
    if "TestCoverage" not in text and "testCoverageEnabled" not in text:
        return enabled
    masked = code(text)
    coverage_blocks = {
        match.end() - 1
        for match in re.finditer(r"\bcreate\s*\((\s*)\)\s*\{", masked)
        if text[match.start(1) : match.end(1)].strip()
        in {'"coverage"', "'coverage'"}
    }
    convention_blocks = {
        match.end() - 1
        for match in re.finditer(
            r"\bcreate\s*\((\s*),\s*coverage\s*->\s*\{", masked
        )
        if name == COVERAGE_PLUGIN
        and text[match.start(1) : match.end(1)].strip() == '"coverage"'
    }
    blocks = []
    for token in COVERAGE_TOKEN.finditer(masked):
        word = token[0]
        if word == "{":
            blocks.append(token.start())
        elif word == "}":
            if blocks:
                blocks.pop()
        else:
            receiver = masked[: token.start()].rstrip()
            if convention_blocks.intersection(blocks) and re.search(
                r"\bcoverage\.$", receiver
            ):
                flag = word.removeprefix("set").lower()
                for setting in enabled:
                    if flag == setting.lower() and re.match(
                        r"\s*\(true\)", masked[token.end() :]
                    ):
                        enabled[setting] += 1
            elif (
                not blocks
                or blocks[-1] not in coverage_blocks
                or receiver.endswith(".")
            ):
                raise ValueError(
                    "coverage flag enabled outside the isolated target: " + name
                )
            elif word in enabled and re.match(
                r"\s*=\s*true\b", masked[token.end() :]
            ):
                enabled[word] += 1
    return enabled


def check_locking_conventions(root):
    """Require each convention to reach Gradle's module locking hook."""
    module_conventions = root / MODULE_CONVENTIONS
    if not module_conventions.is_file() or not re.search(
        r"\bproject\s*\.\s*getDependencyLocking\s*\(\s*\)\s*\.\s*lockAllConfigurations\s*\(\s*\)\s*;",
        code(module_conventions.read_text()),
    ):
        raise ValueError(
            "ModuleConventions.java must enable lockAllConfigurations for every module"
        )
    for name in (
        "AndroidApplicationPlugin.java",
        "AndroidLibraryPlugin.java",
        "AndroidTestPlugin.java",
        "JvmLibraryPlugin.java",
    ):
        path = root / BUILD_LOGIC / name
        if not path.is_file() or not re.search(
            r"\bModuleConventions\s*\.\s*configure\s*\(\s*project\s*\)\s*;",
            code(path.read_text()),
        ):
            raise ValueError(
                name
                + " must enable module locking through ModuleConventions.configure(project)"
            )
    path = root / BUILD_LOGIC / "FeaturePlugin.java"
    feature = path.read_text() if path.is_file() else ""
    if not code_count(
        feature,
        code(feature),
        'project.getPluginManager().apply("tntmux.android-library");',
    ):
        raise ValueError(
            "FeaturePlugin.java must apply tntmux.android-library for module locking"
        )


def module_conventions(root):
    """Read applied build conventions from the included project scripts."""
    return {
        module: module_packages.plugin_ids(
            (
                root
                / "android"
                / module.strip(":").replace(":", "/")
                / "build.gradle.kts"
            ).read_text()
        )
        for module in module_packages.modules(root)
    }


def check_module_conventions(root):
    """Require locking and coverage conventions for each included project."""
    if not (root / ANDROID_SETTINGS).is_file():
        return {}
    inventory = module_conventions(root)
    for module, plugins in inventory.items():
        if module == ":app":
            required = {"tntmux.android-application"}
        elif module.startswith(":feature:"):
            required = {"tntmux.feature"}
        elif JVM_CONVENTION in plugins:
            required = {JVM_CONVENTION}
        elif module in android_sources.EXCLUSIONS["android_modules"]:
            # Coverage leaves these out (coverage-exclusions.json); every other module is measured. Only such a
            # module may be a black-box test module, which drives an app from outside.
            required = (
                {"tntmux.android-test"}
                if "tntmux.android-test" in plugins
                else {"tntmux.android-library"}
            )
        else:
            required = {"tntmux.android-library", "tntmux.coverage"}
        if not required <= plugins:
            raise ValueError(
                f"{module} must apply the build conventions "
                + ", ".join(sorted(required))
            )
    return inventory


def host_test_projects(root, projects):
    """Read the conventions selected by :coverageHost."""
    path = "android/build.gradle.kts"
    script = (root / path).read_text(encoding="utf-8")
    match = re.search(
        r"\bval\s+androidCoverageConventions\s*=\s*setOf\s*\(([^()]*)\)",
        code(script),
    )
    arguments = script[match.start(1) : match.end(1)] if match else ""
    literal = r'"(tntmux\.[\w-]+)"'
    if not re.fullmatch(
        rf"\s*{literal}(?:\s*,\s*{literal})*\s*,?\s*", arguments
    ):
        raise ValueError(
            path
            + " must declare the host coverage conventions as a literal set"
        )
    conventions = {JVM_CONVENTION, *re.findall(literal, arguments)}
    return {
        project
        for project, plugins in projects.items()
        if conventions & plugins
    }


def device_test_projects(root):
    """Read the modules compiled for feedback and installed during device execution."""

    def commands(script):
        path = root / "scripts/android" / script
        if not path.is_file():
            return ""
        return "\n".join(
            line.partition("#")[0]
            for line in path.read_text(encoding="utf-8").splitlines()
        )

    device = commands("run-device-tests.sh")
    installed = set(
        re.findall(r'(?m)^\s*install_apk\s+\S+\s+"\$(\w+)"', device)
    )
    apks = re.findall(
        r'(?m)^\s*(\w+)="\$ROOT/android/([\w/-]+)/build/outputs/apk/androidTest/[^"\n]+"',
        device,
    )
    device_projects = {
        ":" + module.replace("/", ":")
        for variable, module in apks
        if variable in installed
    }
    compile_projects = set(
        re.findall(
            r"(?<![\w:-])((?::[A-Za-z_][\w-]*)+):compileCoverageAndroidTestKotlin(?![\w:-])",
            commands("run-coverage.sh"),
        )
    )
    return device_projects & compile_projects


def check_test_suites(root, sources, projects):
    """Require a scheduled suite for each module with host or device test sources."""
    by_source_set = {"test": [], "androidTest": []}
    for path in sources:
        source = android_sources.module_source(path)
        if (
            not source
            or source[0] == "android/build-logic"
            or not path.endswith(".kt")
        ):
            continue
        module, parts = source
        if (
            len(parts) < 3
            or parts[0] not in by_source_set
            or parts[1] != "kotlin"
        ):
            continue
        project = ":" + module.removeprefix("android/").replace("/", ":")
        by_source_set[parts[0]].append((project, path))
    if by_source_set["test"]:
        host_projects = (
            host_test_projects(root, projects) if projects else set()
        )
        missing = [
            path
            for project, path in by_source_set["test"]
            if project not in host_projects
        ]
        if missing:
            raise ValueError(
                "host test sources outside :coverageHost: " + ", ".join(missing)
            )
    if by_source_set["androidTest"]:
        device_projects = device_test_projects(root) & projects.keys()
        missing = [
            path
            for project, path in by_source_set["androidTest"]
            if project not in device_projects
        ]
        if missing:
            raise ValueError(
                "Android test sources outside the device suites: "
                + ", ".join(missing)
            )


def check_formatter_pins(root, tracked, versions):
    """Check the isolated formatter's plugin, engine, and verification records."""
    if not {"spotless", "ktfmt"} & versions.keys():
        return
    required = {
        "buildscript-gradle.lockfile": f"com.diffplug.spotless:spotless-plugin-gradle:{versions.get('spotless')}=classpath",
        "gradle.lockfile": f"org.jetbrains.kotlinx:ktfmt:{versions.get('ktfmt')}=formatterEngine",
        "settings-gradle.lockfile": "empty=incomingCatalogForLibs0",
    }
    for file, pin in required.items():
        if (
            file not in tracked
            or pin not in (root / file).read_text().splitlines()
        ):
            raise ValueError(
                f"lock the Kotlin formatter at its catalog version in {file}"
            )
    metadata = "gradle/verification-metadata.xml"
    if metadata not in tracked:
        raise ValueError(
            f"commit the Kotlin formatter's verification pins in {metadata}"
        )
    try:
        pins = ET.parse(root / metadata).getroot()
    except ET.ParseError as error:
        raise ValueError(
            f"invalid Kotlin formatter verification pins: {error}"
        ) from error
    namespace = "{https://schema.gradle.org/dependency-verification}"
    configuration = pins.find(f"{namespace}configuration")
    artifacts = pins.findall(f".//{namespace}artifact")
    if (
        configuration is None
        or configuration.findtext(f"{namespace}verify-metadata") != "true"
        or configuration.find(f"{namespace}trusted-artifacts") is not None
        or not artifacts
    ):
        raise ValueError(
            f"require SHA-256 verification for the Kotlin formatter in {metadata}"
        )
    for artifact in artifacts:
        hashes = artifact.findall(f"{namespace}sha256")
        if not hashes or any(
            not re.fullmatch(r"[0-9a-f]{64}", digest.get("value", ""))
            for digest in hashes
        ):
            raise ValueError(
                f"no SHA-256 for {artifact.get('name')} in {metadata}"
            )


def check(root):
    root = Path(root)
    # Python is a system utility here, not a new package-manager dependency
    # graph. Any future third-party Python tool needs exact/hash policy first.
    paths = subprocess.check_output(
        ["git", "-C", str(root), "ls-files", "-co", "--exclude-standard", "-z"],
        text=True,
    ).split("\0")
    tracked = set(
        subprocess.check_output(
            [
                "git",
                "-C",
                str(root),
                "ls-files",
                "-z",
                "--",
                "android",
                "gradle.lockfile",
                "buildscript-gradle.lockfile",
                "settings-gradle.lockfile",
                "gradle/verification-metadata.xml",
            ],
            text=True,
        ).split("\0")
    )
    # A tool may import its own directory's modules: CI's, Android's, and the developer tools'.
    local_modules = {
        folder: {p.stem for p in (root / folder).glob("*.py")}
        for folder in ("scripts/ci", "scripts/dev", "scripts/android")
    }
    sources = android_sources.source_paths(root)
    unsupported = list(android_sources.unsupported_sources(root, sources))
    if unsupported:
        raise ValueError(
            "invalid or disabled Android source sets: " + ", ".join(unsupported)
        )
    for name in filter(None, paths):
        if name.startswith("third_party/"):
            continue
        if name.startswith("android/") and name.endswith(
            ("/build.gradle", "/build.gradle.kts")
        ):
            lockfile = str(Path(name).with_name("gradle.lockfile"))
            if lockfile not in tracked:
                raise ValueError(
                    "Android project needs a committed Gradle lockfile: "
                    + lockfile
                )
        if any(
            fnmatch.fnmatch(Path(name).name, pattern)
            for pattern in (
                "requirements*.txt",
                "pyproject.toml",
                "Pipfile*",
                "poetry.lock",
                "uv.lock",
                "setup.py",
                "setup.cfg",
            )
        ):
            raise ValueError(
                "Python dependency manifests require an exact/hash policy extension"
            )
        if not name.endswith(".py"):
            continue
        allowed = standard_library() | local_modules.get(
            str(Path(name).parent), set()
        )
        for node in ast.walk(ast.parse((root / name).read_text())):
            imports = (
                [alias.name for alias in node.names]
                if isinstance(node, ast.Import)
                else (
                    [node.module or ""]
                    if isinstance(node, ast.ImportFrom)
                    else []
                )
            )
            if any(module.split(".")[0] not in allowed for module in imports):
                raise ValueError(
                    "Python tools must remain standard-library/local-module only: "
                    + name
                )
    check_locking_conventions(root)
    inventory = check_module_conventions(root)
    check_test_suites(root, sources, inventory)
    if CATALOG not in tracked:
        raise ValueError("commit Gradle's pinned version catalog")
    versions, libraries = catalog_pins((root / CATALOG).read_text())
    check_formatter_pins(root, tracked, versions)
    if analysis := versions.get("dependency-analysis"):
        check_dependency_analysis_policy(
            root,
            (
                name
                for name in paths
                if name.endswith((".gradle", ".gradle.kts"))
            ),
        )
        classpath = "android/buildscript-gradle.lockfile"
        plugin = f"com.autonomousapps:dependency-analysis-gradle-plugin:{analysis}=classpath"
        if (
            classpath not in tracked
            or plugin not in (root / classpath).read_text().splitlines()
        ):
            raise ValueError(
                "lock the dependency analysis plugin on Gradle's buildscript classpath"
            )
        reader = re.compile(
            r"org\.jetbrains\.kotlin:kotlin-metadata-jvm:" + EXACT_VERSION
        )
        for module, plugins in sorted(inventory.items()):
            if (
                module != ":core:testing"
                and not COVERAGE_CONVENTIONS.intersection(plugins)
            ):
                continue
            directory = root / "android" / module.strip(":").replace(":", "/")
            lockfile = directory / "gradle.lockfile"
            entries = (
                line.partition("=")
                for line in lockfile.read_text().splitlines()
            )
            if not any(
                reader.fullmatch(component)
                and "dependencyAnalysisKotlinMetadataClasspath"
                in scopes.split(",")
                for component, _, scopes in entries
            ):
                raise ValueError(
                    f"lock the dependency analysis metadata worker in {lockfile.relative_to(root)}"
                )
    version = versions.get("jacoco", "")
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError("AGP and Gradle need one exact JaCoCo release pin")

    app = (root / "android/app/build.gradle.kts").read_text()
    if "tntmux.android-application" not in module_packages.plugin_ids(app):
        raise ValueError(
            "the Android application must use its build convention"
        )
    if re.search(r"apply\s*\(\s*from\s*=", app):
        raise ValueError(
            "use build-logic plugins so Android lint can analyze the app's build script"
        )

    convention = root / COVERAGE_PLUGIN
    coverage = convention.read_text() if convention.is_file() else ""
    if any(
        count != 1
        for count in coverage_flags(coverage, COVERAGE_PLUGIN).values()
    ):
        raise ValueError(
            "coverage must be isolated in the named non-shipping target"
        )
    pin_uses = (
        'String jacocoVersion = ModuleConventions.version(project, "jacoco");',
        "setToolVersion(jacocoVersion)",
        "setJacocoVersion(jacocoVersion)",
        'add("jacocoAgent", ModuleConventions.library(project, "jacoco-agent"))',
        'add("jacocoAnt", ModuleConventions.library(project, "jacoco-ant"))',
    )
    masked_coverage = code(coverage)
    if any(code_count(coverage, masked_coverage, pin) != 1 for pin in pin_uses):
        raise ValueError(
            "AGP and Gradle must read JaCoCo's exact version from the catalog"
        )
    robolectric_projects = set()
    fixture_robolectric = False
    for name in sorted(set(paths)):
        if name.startswith("third_party/") or not (
            name.endswith((".gradle.kts", ".gradle"))
            or name.startswith("android/build-logic/")
            and name.endswith(".java")
        ):
            continue
        text = (root / name).read_text()
        coverage_flags(text, name)
        masked = code(text)
        check_resolution_overrides(text, masked, name)
        check_catalog_imports(text, masked, name)
        if name.endswith(".java"):
            if name.startswith(BUILD_LOGIC):
                check_convention_dependencies(text, masked, name, libraries)
            check_maven_literals(text, masked, name)
            continue
        check_plugin_versions(masked, name)
        plugins = module_packages.plugin_ids(text)
        robolectric = "tntmux.robolectric" in plugins
        if robolectric:
            if not MODULE_CONVENTIONS_IDS.intersection(plugins):
                raise ValueError(
                    "tntmux.robolectric requires a module convention: " + name
                )
            robolectric_projects.add(str(Path(name).parent))
        if check_gradle_dependencies(
            text, masked, name, libraries, robolectric
        ):
            fixture_robolectric = True
        check_maven_literals(text, masked, name)
    if robolectric_projects:
        plugin = root / ROBOLECTRIC_PLUGIN
        text = plugin.read_text() if plugin.is_file() else ""
        masked = code(text)
        required = (
            'test.systemProperty("robolectric.offline", "true")',
            "task.from(sdk)",
            "test.getJvmArgumentProviders().add(sdkPath)",
            "jacoco.setIncludeNoLocationClasses(true)",
            'jacoco.setIncludes(List.of("com.tntmux.*"))',
            'plugins.withPlugin("tntmux.jvm-library", plugin ->',
            "configureJvmClasspaths(project)",
            'configureTests(project, options, "test")',
        )
        if any(not code_count(text, masked, rule) for rule in required):
            raise ValueError(
                "local UI coverage requires verified offline SDKs and sandbox coverage"
            )
    coverage_agent_locked = False
    for name in sorted(
        path for path in tracked if path.endswith("/gradle.lockfile")
    ):
        for entry in (root / name).read_text().splitlines():
            if entry.startswith("org.robolectric:"):
                _, configurations = entry.split("=", 1)
                if name == TEST_FIXTURE_LOCK:
                    if not fixture_robolectric or any(
                        not ROBOLECTRIC_FIXTURE_CLASSPATH.fullmatch(config)
                        for config in configurations.split(",")
                    ):
                        raise ValueError(
                            "Robolectric fixtures require testFixturesCompileOnly without runtime: "
                            + name
                        )
                    continue
                if any(
                    "UnitTest" not in config
                    and config
                    not in {
                        "robolectricSdk",
                        "testCompileClasspath",
                        "testRuntimeClasspath",
                    }
                    for config in configurations.split(",")
                ):
                    raise ValueError(
                        "local UI runtime leaked outside non-shipping host tests: "
                        + name
                    )
                if str(Path(name).parent) not in robolectric_projects:
                    raise ValueError(
                        "local UI coverage requires verified offline SDKs from tntmux.robolectric: "
                        + name
                    )
            if entry.startswith("androidx.compose.ui:ui-test-manifest:"):
                _, configurations = entry.split("=", 1)
                if any(
                    "UnitTest" not in config
                    for config in configurations.split(",")
                ):
                    raise ValueError(
                        "test activity manifest leaked outside non-shipping host tests: "
                        + name
                    )
            if not entry.startswith("org.jacoco:"):
                continue
            coordinate, configurations = entry.split("=", 1)
            if coordinate.split(":")[-1] != version:
                raise ValueError(
                    "unreviewed JaCoCo version in lockfile: " + name
                )
            if (
                name == "android/app/gradle.lockfile"
                and coordinate == "org.jacoco:org.jacoco.agent:" + version
            ):
                coverage_agent_locked |= (
                    "coverageRuntimeClasspath" in configurations.split(",")
                )
            for config in configurations.split(","):
                if not (
                    config.startswith(
                        ("coverage", "jacoco", "androidJacoco", "test")
                    )
                    or "Test" in config
                ):
                    raise ValueError(
                        "JaCoCo leaked into shipping configuration: " + name
                    )
    if not coverage_agent_locked:
        raise ValueError(
            "coverage runtime agent missing from lockfile; resolve host pins with -PtntmuxCoverage=true"
        )


def check_apk(path, root=Path(__file__).resolve().parents[2]):
    """An ordinary APK carries the required JNI libraries for every ABI and no JaCoCo runtime."""
    settings = dict(
        re.findall(
            r"(?m)^[ \t]*(library|abis)[ \t]*=(.*)$",
            (root / FFI_INPUTS).read_text(),
        )
    )
    library = settings.get("library", "").strip()
    abis = set(settings.get("abis", "").split())
    if not library or not abis:
        raise ValueError(
            f"{FFI_INPUTS} must name the FFI library and its supported ABIs"
        )
    required_jni = (
        f"lib{library}.so",
        "libjnidispatch.so",
        "libjni_cb_term.so",
        "libtntmux_gl.so",
    )
    with zipfile.ZipFile(path) as archive:
        entries = {
            entry.filename: entry.file_size for entry in archive.infolist()
        }
        # Other native libraries can make the APK installable on an ABI even if the FFI build omits it.
        abis.update(
            match[1]
            for name in entries
            if (match := re.fullmatch(r"lib/([^/]+)/[^/]+\.so", name))
        )
        for name in entries:
            if re.fullmatch(
                r"classes\d*\.dex", name
            ) and b"org/jacoco" in archive.read(name):
                raise ValueError("JaCoCo leaked into ordinary application APK")
        libraries = {
            f"lib/{abi}/{filename}" for abi in abis for filename in required_jni
        }
        missing = sorted(
            libraries - {name for name, size in entries.items() if size}
        )
        if missing:
            raise ValueError(
                "Ordinary application APK lacks native libraries: "
                + ", ".join(missing)
            )


if __name__ == "__main__":
    try:
        if sys.argv[1:2] == ["--apk"]:
            check_apk(sys.argv[2])
            print(
                "ordinary APK has the required JNI libraries for each supported ABI and no JaCoCo runtime"
            )
        else:
            check(Path(__file__).resolve().parents[2])
    except (
        ValueError,
        OSError,
        KeyError,
        IndexError,
        zipfile.BadZipFile,
    ) as error:
        print("Android build policy: " + str(error), file=sys.stderr)
        sys.exit(1)
