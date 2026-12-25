package com.tntmux.buildlogic;

import org.gradle.api.JavaVersion;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.plugins.JavaPluginExtension;
import org.jetbrains.kotlin.gradle.dsl.JvmTarget;
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile;

/** Configures a Kotlin JVM library and includes it in host coverage. */
public final class JvmLibraryPlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    project.getPluginManager().apply("java-library");
    project.getPluginManager().apply("org.jetbrains.kotlin.jvm");
    ModuleConventions.configure(project);
    String target = ModuleConventions.version(project, "java-target");
    JavaPluginExtension java = project.getExtensions().getByType(JavaPluginExtension.class);
    java.setSourceCompatibility(JavaVersion.toVersion(target));
    java.setTargetCompatibility(JavaVersion.toVersion(target));
    project.getTasks().withType(KotlinJvmCompile.class).configureEach(
        task -> task.getCompilerOptions().getJvmTarget().set(JvmTarget.Companion.fromTarget(target)));
    project.getPluginManager().apply("tntmux.coverage");
  }
}
