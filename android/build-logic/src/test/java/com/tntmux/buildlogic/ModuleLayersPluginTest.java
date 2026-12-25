package com.tntmux.buildlogic;

import static org.junit.Assert.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.gradle.api.Project;
import org.gradle.api.artifacts.dsl.DependencyHandler;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The module layers' rules, over dependency graphs shaped like the build's. */
public final class ModuleLayersPluginTest {
  private static List<String> violations(String... edges) {
    Map<String, Set<String>> graph = new TreeMap<>();
    for (int i = 0; i < edges.length; i += 2) {
      graph.computeIfAbsent(edges[i], path -> new TreeSet<>()).add(edges[i + 1]);
    }
    return ModuleLayersPlugin.violations(graph);
  }

  @Test
  public void eachLayerMayDependOnItselfAndTheLayersBelow() {
    assertEquals(
        List.of(),
        violations(
            ":app", ":feature:desktop",
            ":core:testing", ":terminal:engine",
            ":feature:desktop", ":terminal:input",
            ":terminal:engine", ":diagnostics",
            ":core:workspace", ":core:model",
            ":core:workspace", ":programs",
            ":programs", ":termlib",
            ":core:connections", ":ffi"));
  }

  @Test
  public void aModuleDependingOnAHigherLayerFails() {
    assertEquals(
        List.of(":core:model -> :feature:hosts: a module depends only on its own layer or lower ones."),
        violations(":core:model", ":feature:hosts"));
  }

  @Test
  public void theAppItsSmokeAndTheTestFixturesDontDependOnEachOther() {
    assertEquals(
        List.of(
            ":app -> :core:testing: modules in this layer don't depend on each other.",
            ":app:smoke -> :app: modules in this layer don't depend on each other."),
        violations(":app", ":core:testing", ":app:smoke", ":app"));
  }

  @Test
  public void shippedCodeNeverDependsOnAModulesTestFixtures() {
    assertEquals(
        List.of(":core:tmux -> testFixtures(:core:keyvault): shipped code doesn't depend on test fixtures."),
        violations(":core:tmux", ModuleLayersPlugin.testFixtures(":core:keyvault")));
  }

  @Test
  public void shippedCodeNeverDependsOnTheTestFixtures() {
    assertEquals(
        List.of(":core:data -> :core:testing: a module depends only on its own layer or lower ones."),
        violations(":core:data", ":core:testing"));
  }

  @Test
  public void programPluginsReachTheNativeClientByNoRoute() {
    assertEquals(
        List.of(":programs reaches :ffi: program plugins read only the screen and tmux's state."),
        violations(":programs", ":termlib", ":termlib", ":ffi"));
  }

  @Test
  public void aModuleInNoLayerFails() {
    assertEquals(
        List.of(":app -> :widgets: :widgets is in no layer. Add it to one, here and in the module map."),
        violations(":app", ":widgets"));
    Map<String, Set<String>> alone = new TreeMap<>(Map.of(":widgets", Set.of()));
    assertEquals(
        List.of(":widgets is in no layer. Add it to one, here and in the module map."),
        ModuleLayersPlugin.violations(alone));
  }

  @Test
  public void onlyTheMainClasspathsAreShipped() {
    for (String name : List.of("compileClasspath", "runtimeClasspath", "debugCompileClasspath",
        "releaseRuntimeClasspath", "coverageCompileClasspath")) {
      assertEquals(name, true, ModuleLayersPlugin.shipped(name));
    }
    for (String name : List.of("testCompileClasspath", "testRuntimeClasspath", "debugUnitTestCompileClasspath",
        "debugAndroidTestRuntimeClasspath", "testFixturesCompileClasspath", "debugTestFixturesRuntimeClasspath",
        "kotlinCompilerClasspath", "implementation", "debugApi")) {
      assertEquals(name, false, ModuleLayersPlugin.shipped(name));
    }
  }

  @Rule public TemporaryFolder directory = new TemporaryFolder();

  @Test
  public void everyConfigurationBehindAMainClasspathIsRead() throws Exception {
    Project root = ProjectBuilder.builder().withName("root").withProjectDir(directory.newFolder("root")).build();
    Project model = module(root, "model");
    model.getPluginManager().apply("java-test-fixtures");
    Project ui = module(root, "ui");
    Project tested = module(root, "tested");
    Project app = module(root, "app");
    DependencyHandler dependencies = app.getDependencies();
    dependencies.add("compileOnlyApi", dependencies.project(Map.of("path", ":model")));
    dependencies.add("runtimeOnly", dependencies.project(Map.of("path", ":ui")));
    dependencies.add("implementation", dependencies.testFixtures(dependencies.project(Map.of("path", ":model"))));
    dependencies.add("testImplementation", dependencies.project(Map.of("path", ":tested")));
    Map<String, Set<String>> edges = ModuleLayersPlugin.edges(root);
    assertEquals(Set.of(":app", ":model", ":tested", ":ui"), edges.keySet());
    assertEquals(Set.of(":model", ":ui", ModuleLayersPlugin.testFixtures(":model")), edges.get(":app"));
    assertEquals(Set.of(), edges.get(":tested"));
  }

  private Project module(Project root, String name) throws Exception {
    Project project =
        ProjectBuilder.builder().withName(name).withParent(root).withProjectDir(directory.newFolder(name)).build();
    project.getPluginManager().apply("java-library");
    return project;
  }
}
