package com.tntmux.buildlogic;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipFile;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.transform.CacheableTransform;
import org.gradle.api.artifacts.transform.InputArtifact;
import org.gradle.api.artifacts.transform.TransformAction;
import org.gradle.api.artifacts.transform.TransformOutputs;
import org.gradle.api.artifacts.transform.TransformParameters;
import org.gradle.api.file.FileSystemLocation;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;

/** Makes the AndroidX Test bytecode available to JVM Robolectric tests. */
@CacheableTransform
public abstract class AarClassesJar implements TransformAction<TransformParameters.None> {
  @InputArtifact
  @PathSensitive(PathSensitivity.NAME_ONLY)
  public abstract Provider<FileSystemLocation> getAar();

  @Override
  public void transform(TransformOutputs outputs) {
    File input = getAar().get().getAsFile();
    try (var aar = new ZipFile(input)) {
      var classes = aar.getEntry("classes.jar");
      if (classes == null) {
        throw new GradleException("Missing classes.jar in " + input.getName());
      }
      File output = outputs.file(input.getName().replaceFirst("\\.aar$", ".jar"));
      try (var bytes = aar.getInputStream(classes)) {
        Files.copy(bytes, output.toPath(), StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException error) {
      throw new GradleException("Cannot extract classes.jar from " + input.getName(), error);
    }
  }
}
