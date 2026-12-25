package com.tntmux.buildlogic;

import org.gradle.api.Plugin;
import org.gradle.api.Project;

/** Configures a Compose feature. */
public final class FeaturePlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("tntmux.android-library");
    project.getPluginManager().apply("tntmux.compose");
    project.getPluginManager().apply("tntmux.coverage");
  }
}
