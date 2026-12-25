package com.tntmux.buildlogic;

import com.android.build.api.dsl.CommonExtension;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Properties;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.type.ArtifactTypeDefinition;
import org.gradle.api.attributes.LibraryElements;
import org.gradle.api.attributes.java.TargetJvmEnvironment;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension;

/** Configures host tests to use Robolectric SDKs verified by Gradle. */
public final class RobolectricPlugin implements Plugin<Project> {
  public abstract static class Options {
    public abstract Property<Boolean> getInstrumentSandboxClasses();

    public abstract ListProperty<String> getExcludedProbePackages();
  }

  @Override
  public void apply(Project project) {
    Options options = project.getExtensions().create("robolectric", Options.class);
    options.getInstrumentSandboxClasses().convention(true);
    options.getExcludedProbePackages().convention(List.of());
    var plugins = project.getPluginManager();
    plugins.withPlugin("com.android.application", plugin -> configureAndroidTests(project, options));
    plugins.withPlugin("com.android.library", plugin -> configureAndroidTests(project, options));
    plugins.withPlugin("tntmux.jvm-library", plugin -> {
      configureJvmClasspaths(project);
      configureTests(project, options, "test");
    });
  }

  private static void configureAndroidTests(Project project, Options options) {
    project.getExtensions().getByType(CommonExtension.class)
        .getTestOptions().getUnitTests().setIncludeAndroidResources(true);
    configureTests(project, options, "testCoverageUnitTest");
  }

  private static void configureJvmClasspaths(Project project) {
    // The parent-classloader SDK supplies annotation types before the sandbox starts.
    var stubs = project.files(androidStubs(project));
    project.getDependencies().add("testCompileOnly", stubs);
    project.getTasks().withType(Test.class).configureEach(test ->
        test.setClasspath(test.getClasspath().plus(stubs)));
    var artifactType = ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE;
    project.getDependencies().registerTransform(AarClassesJar.class, transform -> {
      transform.getFrom().attribute(artifactType, "aar");
      transform.getTo().attribute(artifactType, ArtifactTypeDefinition.JAR_TYPE);
    });
    var jars = project.getObjects().named(LibraryElements.class, LibraryElements.JAR);
    var android = project.getObjects().named(TargetJvmEnvironment.class, TargetJvmEnvironment.ANDROID);
    for (String name : List.of("testCompileClasspath", "testRuntimeClasspath")) {
      project.getConfigurations().named(name, configuration -> {
        configuration.getAttributes().attribute(artifactType, ArtifactTypeDefinition.JAR_TYPE);
        configuration.getAttributes().attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, jars);
        // Use the same Android dependency variants as the other Robolectric tests.
        configuration.getAttributes().attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, android);
      });
    }
  }

  private static File androidStubs(Project project) {
    String platform = "android-" + ModuleConventions.version(project, "android-compile-sdk")
        + "." + ModuleConventions.version(project, "android-compile-sdk-minor");
    var root = project.getIsolated().getRootProject().getProjectDirectory();
    var properties = root.file("local.properties");
    var providers = project.getProviders();
    String directory = providers.fileContents(properties).getAsText().map(RobolectricPlugin::sdkDirectory)
        .orElse(providers.environmentVariable("ANDROID_HOME"))
        .orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
        .getOrNull();
    if (directory == null) {
      throw new GradleException("Set sdk.dir or ANDROID_HOME to the pinned Android SDK for Robolectric");
    }
    File stubs = root.getAsFile().toPath().resolve(directory)
        .resolve("platforms/" + platform + "/android.jar").toFile();
    if (!stubs.isFile()) {
      throw new GradleException("Install the pinned Android SDK platform " + platform + " for Robolectric");
    }
    return stubs;
  }

  private static String sdkDirectory(String text) {
    Properties properties = new Properties();
    try {
      properties.load(new StringReader(text));
    } catch (IOException error) {
      throw new UncheckedIOException(error);
    }
    return properties.getProperty("sdk.dir");
  }

  private static void configureTests(Project project, Options options, String coverageTest) {
    project.getDependencies().add("testImplementation", ModuleConventions.library(project, "robolectric"));

    var sdk = project.getConfigurations().create("robolectricSdk", config -> {
      config.setCanBeConsumed(false);
      config.setCanBeResolved(true);
    });
    project.getDependencies().add("robolectricSdk", ModuleConventions.library(project, "robolectric-sdk"));
    Provider<Directory> directory = project.getLayout().getBuildDirectory().dir("robolectric-sdk");
    TaskProvider<Sync> prepare = project.getTasks().register("prepareRobolectricSdk", Sync.class, task -> {
      task.from(sdk);
      task.into(directory);
    });
    RobolectricSdkPath sdkPath = project.getObjects().newInstance(RobolectricSdkPath.class);
    sdkPath.getDirectory().set(directory);
    project.getTasks().withType(Test.class).configureEach(test -> {
      test.dependsOn(prepare);
      test.systemProperty("robolectric.offline", "true");
      test.getJvmArgumentProviders().add(sdkPath);
      test.jvmArgs(
          "--add-opens=java.base/java.lang=ALL-UNNAMED",
          "--add-opens=java.base/java.util=ALL-UNNAMED",
          "--add-opens=java.base/java.io=ALL-UNNAMED",
          "--add-opens=java.base/java.net=ALL-UNNAMED",
          "--add-opens=java.base/java.security=ALL-UNNAMED",
          "--add-opens=java.base/java.text=ALL-UNNAMED",
          "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
          "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
          "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED");
    });
    project.getPluginManager().withPlugin("jacoco", plugin ->
        project.getTasks().withType(Test.class).configureEach(test -> {
          if (!test.getName().equals(coverageTest) || !options.getInstrumentSandboxClasses().get()) {
            return;
          }
          var jacoco = test.getExtensions().findByType(JacocoTaskExtension.class);
          if (jacoco != null) {
            // Robolectric loads sandbox classes without a CodeSource URL.
            jacoco.setIncludeNoLocationClasses(true);
            jacoco.setIncludes(List.of("com.tntmux.*"));
            jacoco.setExcludes(options.getExcludedProbePackages().get());
          }
        }));
  }
}
