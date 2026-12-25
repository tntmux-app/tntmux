package com.tntmux.buildlogic;

import com.android.build.api.dsl.CommonExtension;
import com.android.build.api.dsl.LibraryExtension;
import org.gradle.api.JavaVersion;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

/** Configures an Android library with the pinned SDK and Java target. */
public final class AndroidLibraryPlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("com.android.library");
    ModuleConventions.configure(project);
    configureSdk(project, project.getExtensions().getByType(LibraryExtension.class));
  }

  static void configureSdk(Project project, CommonExtension android) {
    android.setCompileSdk(Integer.parseInt(ModuleConventions.version(project, "android-compile-sdk")));
    android.setCompileSdkMinor(
        Integer.parseInt(ModuleConventions.version(project, "android-compile-sdk-minor")));
    android.setBuildToolsVersion(ModuleConventions.version(project, "android-build-tools"));
    android.getDefaultConfig().setMinSdk(
        Integer.parseInt(ModuleConventions.version(project, "android-min-sdk")));

    JavaVersion target = JavaVersion.toVersion(ModuleConventions.version(project, "java-target"));
    android.getCompileOptions().setSourceCompatibility(target);
    android.getCompileOptions().setTargetCompatibility(target);
  }
}
