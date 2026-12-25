"""Exercise the published Wrapper JAR against local fixture distributions."""

import hashlib
import io
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]


class GradleWrapperTests(unittest.TestCase):
    def test_a_warm_distribution_cannot_outlive_its_approved_digest(self):
        with tempfile.TemporaryDirectory(prefix="gradle wrapper ") as directory:
            root = Path(directory)
            wrapper = root / "android/gradle/wrapper"
            shutil.copytree(ROOT / "android/gradle/wrapper", wrapper)
            for launcher in ("gradlew", "gradlew.bat"):
                shutil.copy2(
                    ROOT / "android" / launcher, root / "android" / launcher
                )
            guard = Path("scripts/android/GradleWrapper.java")
            (root / guard).parent.mkdir(parents=True)
            shutil.copy2(ROOT / guard, root / guard)

            source = root / "GradleMain.java"
            source.write_text("""\
package org.gradle.launcher;
public class GradleMain {
  public static void main(String[] args) {
    System.out.println("Verified Gradle fixture");
  }
}
""")
            javac = (
                str(Path(os.environ["JAVA_HOME"]) / "bin/javac")
                if os.environ.get("JAVA_HOME")
                else "javac"
            )
            subprocess.run(
                [javac, "--release", "17", "-d", str(root), str(source)],
                check=True,
                timeout=20,
            )
            launcher_jar = io.BytesIO()
            launcher_class = "org/gradle/launcher/GradleMain.class"
            with zipfile.ZipFile(launcher_jar, "w") as jar:
                jar.write(root / launcher_class, launcher_class)
            archive = root / "gradle-fixture-bin.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                for name in (
                    "gradle-fixture/",
                    "gradle-fixture/bin/",
                    "gradle-fixture/lib/",
                ):
                    bundle.writestr(name, "")
                bundle.writestr("gradle-fixture/bin/gradle", "")
                bundle.writestr(
                    "gradle-fixture/lib/gradle-launcher-1.0.jar",
                    launcher_jar.getvalue(),
                )
            checksum = hashlib.sha256(archive.read_bytes()).hexdigest()

            properties = wrapper / "gradle-wrapper.properties"
            text = properties.read_text()
            original = re.search(
                r"(?m)^distributionSha256Sum=([0-9a-f]{64})$", text
            )[1]
            text = re.sub(
                r"(?m)^distributionUrl=.*$",
                "distributionUrl=" + archive.as_uri(),
                text.replace(original, checksum),
            )
            properties.write_text(text)
            env = {**os.environ, "GRADLE_USER_HOME": str(root / "gradle-home")}
            for key in (
                "JAVA_OPTS",
                "GRADLE_OPTS",
                "JDK_JAVA_OPTIONS",
                "JAVA_TOOL_OPTIONS",
            ):
                env.pop(key, None)
            if os.name == "nt":
                command = [
                    "cmd.exe",
                    "/d",
                    "/c",
                    str(root / "android/gradlew.bat"),
                    "--version",
                ]
            else:
                command = [str(root / "android/gradlew"), "--version"]

            def run():
                return subprocess.run(
                    command,
                    cwd=root,
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=20,
                )

            installed = run()
            self.assertEqual(
                0, installed.returncode, installed.stdout + installed.stderr
            )
            self.assertIn("Verified Gradle fixture", installed.stdout)
            warm = run()
            self.assertEqual(0, warm.returncode, warm.stdout + warm.stderr)
            self.assertNotIn("Downloading", warm.stdout)

            wrong_checksum = "0" * 64
            properties.write_text(
                text.replace(
                    f"distributionSha256Sum={checksum}",
                    f"distributionSha256Sum={wrong_checksum}",
                )
            )
            changed = run()
            self.assertNotEqual(
                0, changed.returncode, changed.stdout + changed.stderr
            )
            self.assertIn("distributionSha256Sum", changed.stderr)
            self.assertNotIn("Verified Gradle fixture", changed.stdout)

            # With matching paths, the standard wrapper checks the original archive against the new pin.
            properties.write_text(text.replace(checksum, wrong_checksum))
            cold = run()
            self.assertNotEqual(0, cold.returncode, cold.stdout + cold.stderr)
            self.assertIn(
                "Verification of Gradle distribution failed", cold.stderr
            )
