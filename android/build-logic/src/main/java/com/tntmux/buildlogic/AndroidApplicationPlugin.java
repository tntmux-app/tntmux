package com.tntmux.buildlogic;

import com.android.build.api.dsl.ApplicationExtension;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

/** Configures the Android app module. */
public final class AndroidApplicationPlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("com.android.application");
    ModuleConventions.configure(project);
    ApplicationExtension android = project.getExtensions().getByType(ApplicationExtension.class);
    AndroidLibraryPlugin.configureSdk(project, android);
    android.getDefaultConfig().setTargetSdk(
        Integer.parseInt(ModuleConventions.version(project, "android-target-sdk")));
    android.getDefaultConfig().setTestInstrumentationRunner("androidx.test.runner.AndroidJUnitRunner");
    project.getPluginManager().apply("tntmux.coverage");
  }
}
