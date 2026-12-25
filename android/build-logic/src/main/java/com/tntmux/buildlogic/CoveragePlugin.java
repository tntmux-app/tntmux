package com.tntmux.buildlogic;

import com.android.build.api.artifact.ScopedArtifact;
import com.android.build.api.dsl.BuildType;
import com.android.build.api.dsl.CommonExtension;
import com.android.build.api.dsl.TestedExtension;
import com.android.build.api.variant.ApplicationAndroidComponentsExtension;
import com.android.build.api.variant.LibraryAndroidComponentsExtension;
import com.android.build.api.variant.ScopedArtifacts;
import com.android.build.api.variant.Variant;
import kotlin.Unit;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.Sync;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.testing.jacoco.plugins.JacocoPluginExtension;

/** Publishes a module's original class files and host-test execution data to the aggregate report. */
public final class CoveragePlugin implements Plugin<Project> {
  @Override
  public void apply(Project project) {
    String jacocoVersion = ModuleConventions.version(project, "jacoco");
    var plugins = project.getPluginManager();
    plugins.withPlugin("jacoco", plugin -> {
      project.getExtensions().getByType(JacocoPluginExtension.class).setToolVersion(jacocoVersion);
      // AGP resets the Gradle extension while initializing coverage transforms.
      project.getDependencies().add("jacocoAgent", ModuleConventions.library(project, "jacoco-agent"));
      project.getDependencies().add("jacocoAnt", ModuleConventions.library(project, "jacoco-ant"));
    });
    plugins.withPlugin("com.android.application", plugin -> configureAndroid(project, jacocoVersion, true));
    plugins.withPlugin("com.android.library", plugin -> configureAndroid(project, jacocoVersion, false));
    plugins.withPlugin("java-library", plugin -> configureJvm(project));
  }

  private static void configureAndroid(Project project, String jacocoVersion, boolean application) {
    CommonExtension extension = project.getExtensions().getByType(CommonExtension.class);
    BuildType debug = extension.getBuildTypes().getByName("debug");
    extension.getBuildTypes().create("coverage", coverage -> {
      coverage.initWith(debug);
      coverage.getMatchingFallbacks().add("debug");
      coverage.setEnableUnitTestCoverage(true);
      if (application) {
        coverage.setEnableAndroidTestCoverage(true);
      }
    });
    extension.getTestCoverage().setJacocoVersion(jacocoVersion);
    if (project.getProviders().gradleProperty("tntmuxCoverage").map("true"::equals).getOrElse(false)) {
      ((TestedExtension) extension).setTestBuildType("coverage");
    }
    Provider<Directory> output = project.getLayout().getBuildDirectory().dir("host-coverage/classes");
    TaskProvider<CoverageClasses> collect = project.getTasks().register(
        "collectHostCoverageClasses", CoverageClasses.class, task -> {
          task.includeCompiledClasses();
          task.into(output);
        });
    if (application) {
      var components = project.getExtensions().getByType(ApplicationAndroidComponentsExtension.class);
      components.onVariants(components.selector().withBuildType("coverage"),
          variant -> {
            collectAndroidClasses(variant, collect);
            return Unit.INSTANCE;
          });
    } else {
      var components = project.getExtensions().getByType(LibraryAndroidComponentsExtension.class);
      components.onVariants(components.selector().withBuildType("coverage"),
          variant -> {
            collectAndroidClasses(variant, collect);
            return Unit.INSTANCE;
          });
    }
    publishHostCoverage(project, true, output, collect);
  }

  private static void configureJvm(Project project) {
    project.getPluginManager().apply("jacoco");
    var main = project.getExtensions().getByType(SourceSetContainer.class).named("main");
    Provider<Directory> output = project.getLayout().getBuildDirectory().dir("host-coverage/classes");
    var collect = project.getTasks().register("collectHostCoverageClasses", Sync.class, task -> {
      task.from(main.map(sourceSet -> sourceSet.getOutput().getClassesDirs()));
      task.include("**/*.class");
      task.into(output);
    });
    publishHostCoverage(project, false, output, collect);
  }

  private static void publishHostCoverage(
      Project project, boolean android, Provider<Directory> output, TaskProvider<?> collect) {
    Configuration classes = project.getConfigurations().consumable("hostCoverageClasses").get();
    classes.getOutgoing().artifact(output, artifact -> artifact.builtBy(collect));
    Configuration probes = project.getConfigurations().consumable("hostCoverageProbes").get();
    boolean hasTests = !project.fileTree("src/test/kotlin", tree -> tree.include("**/*.kt")).isEmpty();
    String debugTest = android ? "testDebugUnitTest" : "test";
    project.getTasks().register("checkHostDebug", task -> {
      if (hasTests) {
        task.dependsOn(debugTest);
      }
    });
    if (hasTests) {
      String coverageTest = android ? "testCoverageUnitTest" : "test";
      String executionFile = android
          ? "outputs/unit_test_code_coverage/coverageUnitTest/testCoverageUnitTest.exec"
          : "jacoco/test.exec";
      probes.getOutgoing().artifact(project.getLayout().getBuildDirectory().file(executionFile),
          artifact -> artifact.builtBy(coverageTest));
    }
    project.getPluginManager().apply("com.autonomousapps.dependency-analysis");
  }

  private static void collectAndroidClasses(Variant variant, TaskProvider<CoverageClasses> collect) {
    variant.getArtifacts().forScope(ScopedArtifacts.Scope.PROJECT).use(collect).toGet(
        ScopedArtifact.POST_COMPILATION_CLASSES.INSTANCE,
        CoverageClasses::getCompiledJars,
        CoverageClasses::getCompiledDirectories);
  }
}
