package com.tntmux.buildlogic;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.gradle.api.Project;
import org.gradle.api.artifacts.MinimalExternalModuleDependency;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.VersionCatalog;
import org.gradle.api.artifacts.VersionCatalogsExtension;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.testing.Test;
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile;

/** Sets the dependency and host-test defaults for an Android or JVM module. */
final class ModuleConventions {
  private ModuleConventions() {}

  /**
   * The compiler's unused-code diagnostics, raised to errors since a compiler warning reads the whole tree. The first
   * five come from the extra checkers, which -Wextra turns on.
   */
  static final List<String> UNUSED_CODE =
      List.of(
          "UNUSED_VARIABLE",
          "VARIABLE_NEVER_READ",
          "ASSIGNED_VALUE_IS_NEVER_READ",
          "VARIABLE_INITIALIZER_IS_REDUNDANT",
          "UNUSED_ANONYMOUS_PARAMETER",
          "UNUSED_EXPRESSION",
          "UNUSED_LAMBDA_EXPRESSION");

  /** The modules whose sources others write: termlib's upstream code and :ffi's generated bindings. */
  static final List<String> SOURCES_NOT_OURS = List.of(":termlib", ":ffi");

  static String version(Project project, String alias) {
    return catalog(project).findVersion(alias).orElseThrow().getRequiredVersion();
  }

  static Provider<MinimalExternalModuleDependency> library(Project project, String alias) {
    return catalog(project).findLibrary(alias).orElseThrow();
  }

  private static VersionCatalog catalog(Project project) {
    return project.getExtensions().getByType(VersionCatalogsExtension.class).named("libs");
  }

  /**
   * The compiler arguments that turn on the extra checkers and raise {@link #UNUSED_CODE} to errors in a module,
   * unless others write its sources.
   */
  static List<String> unusedCodeArguments(String path) {
    if (SOURCES_NOT_OURS.contains(path)) {
      return List.of();
    }
    List<String> arguments = new ArrayList<>(List.of("-Wextra"));
    UNUSED_CODE.forEach(diagnostic -> arguments.add("-Xwarning-level=" + diagnostic + ":error"));
    return arguments;
  }

  static void configure(Project project) {
    project.getDependencyLocking().lockAllConfigurations();
    project.getPluginManager().apply(BindingConsumersPlugin.class);
    String consumer = project.getPath();
    if (!project.getPluginManager().hasPlugin("com.android.application")) {
      project.getConfigurations().configureEach(configuration ->
          configuration.getDependencies().withType(ProjectDependency.class).all(dependency -> {
            String producer = dependency.getPath();
            if (!consumer.equals(producer) && producer.startsWith(":feature:")) {
              throw new IllegalArgumentException(consumer + " depends on feature " + producer);
            }
          }));
    }

    List<String> unusedCode = unusedCodeArguments(consumer);
    project.getTasks().withType(KotlinJvmCompile.class).configureEach(
        task -> task.getCompilerOptions().getFreeCompilerArgs().addAll(unusedCode));

    project.getTasks().withType(Test.class).configureEach(test -> {
      test.setMaxParallelForks(1);
      test.getTimeout().set(Duration.ofMinutes(12));
    });
  }
}
