package com.tntmux.buildlogic;

import com.android.build.api.dsl.CommonExtension;
import java.util.List;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

/** Enables Compose in an Android module. */
public final class ComposePlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    var plugins = project.getPluginManager();
    plugins.withPlugin("com.android.application", plugin -> enableCompose(project));
    plugins.withPlugin("com.android.library", plugin -> {
      enableCompose(project);
      alignAndroidx(project);
    });
  }

  private static void enableCompose(Project project) {
    project.getPluginManager().apply("org.jetbrains.kotlin.plugin.compose");
    project.getExtensions().getByType(CommonExtension.class).getBuildFeatures().setCompose(true);
  }

  // Compose libraries resolve the versions used with the app's navigation and lifecycle libraries.
  private static void alignAndroidx(Project project) {
    List.of(
            "androidx-annotation",
            "androidx-lifecycle-common",
            "androidx-lifecycle-runtime",
            "androidx-lifecycle-runtime-compose",
            "androidx-lifecycle-viewmodel",
            "androidx-lifecycle-viewmodel-savedstate",
            "androidx-navigationevent",
            "androidx-navigationevent-compose",
            "androidx-savedstate",
            "androidx-savedstate-compose")
        .forEach(alias -> project.getDependencies().getConstraints().add(
            "implementation", ModuleConventions.library(project, alias).get()));
  }
}
