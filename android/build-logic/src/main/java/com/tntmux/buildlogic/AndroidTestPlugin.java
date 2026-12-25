package com.tntmux.buildlogic;

import com.android.build.api.dsl.TestExtension;
import org.gradle.api.Plugin;
import org.gradle.api.Project;

/** Configures a black-box test module, which drives another module's app from outside, from an APK of its own. */
public final class AndroidTestPlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("com.android.test");
    ModuleConventions.configure(project);
    TestExtension android = project.getExtensions().getByType(TestExtension.class);
    AndroidLibraryPlugin.configureSdk(project, android);
    android.getDefaultConfig().setTargetSdk(
        Integer.parseInt(ModuleConventions.version(project, "android-target-sdk")));
    android.getDefaultConfig().setTestInstrumentationRunner("androidx.test.runner.AndroidJUnitRunner");
  }
}
