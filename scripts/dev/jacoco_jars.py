"""The pinned JaCoCo and ASM jars, from Gradle's cache, for the scripts/dev coverage tools.

Each jar is checked against the SHA-256 that `android/gradle/verification-metadata.xml` pins for
it before use.
"""

import hashlib
import os
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]


def tool_components():
    """Read the versions resolved by the app's locked coverage tools."""
    lock = ROOT / "android/app/gradle.lockfile"
    coordinates = []
    for line in lock.read_text(encoding="utf-8").splitlines():
        coordinate, _, configurations = line.partition("=")
        if (
            "coverageTools" in configurations.split(",")
            and coordinate != "empty"
        ):
            coordinates.append(tuple(coordinate.split(":")))
    if not coordinates:
        raise SystemExit(
            "jacoco_jars: no coverage tools in android/app/gradle.lockfile"
        )
    return coordinates


def pinned(group, name, version):
    """The pinned SHA-256 hashes of a component's jar, from the verification metadata."""
    namespace = {"m": "https://schema.gradle.org/dependency-verification"}
    tree = ET.parse(ROOT / "android/gradle/verification-metadata.xml")
    sums = set()
    for component in tree.getroot().iterfind(".//m:component", namespace):
        if (
            component.get("group"),
            component.get("name"),
            component.get("version"),
        ) != (group, name, version):
            continue
        for artifact in component.iterfind("m:artifact", namespace):
            if artifact.get("name") == f"{name}-{version}.jar":
                sums.update(
                    s.get("value")
                    for s in artifact.iterfind("m:sha256", namespace)
                )
    return sums


def classpath():
    """The verified jars of components, as a Java classpath."""
    cache = (
        Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
        / "caches/modules-2/files-2.1"
    )
    jars = []
    for group, name, version in tool_components():
        sums = pinned(group, name, version)
        found = [
            p
            for p in (cache / group / name / version).glob(
                f"*/{name}-{version}.jar"
            )
            if hashlib.sha256(p.read_bytes()).hexdigest() in sums
        ]
        if not sums:
            raise SystemExit(
                f"jacoco_jars: android/gradle/verification-metadata.xml pins no SHA-256 for "
                f"{group}:{name}:{version}"
            )
        if not found:
            raise SystemExit(
                f"jacoco_jars: no verified {group}:{name}:{version} jar in Gradle's cache; fetch it "
                "once with: cd android && ./gradlew :app:resolveCoverageDependencies"
            )
        jars.append(str(found[0]))
    return os.pathsep.join(jars)
