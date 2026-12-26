package com.tntmux.buildlogic;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ComponentSelector;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Tests coverage-isolation graph walking and task checks. */
public final class CheckCoverageIsolationTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();

  @Test
  public void cleanGraphProducesNoLeaksAndPassesCheck() {
    ResolvedComponentResult leaf =
        component(moduleId("androidx.core", "core"), moduleVersion("androidx.core", "core"), Set.of());
    ResolvedComponentResult root =
        component(projectId(":app"), null, Set.of(resolvedEdge(leaf)));

    assertEquals(Set.of(), CheckCoverageIsolation.leakedProjects(root));
    assertEquals(Set.of(), CheckCoverageIsolation.leakedModules(root));

    CheckCoverageIsolation task = newTask();
    task.getLeakedProjects().put("debugRuntimeClasspath", CheckCoverageIsolation.leakedProjects(root));
    task.getLeakedModules().put("debugRuntimeClasspath", CheckCoverageIsolation.leakedModules(root));
    task.check();
  }

  @Test
  public void transitiveSharedTestFixturesFailCheck() {
    ResolvedComponentResult fixtures = component(projectId(":core:testing"), null, Set.of());
    ResolvedComponentResult mid = component(projectId(":core:ui"), null, Set.of(resolvedEdge(fixtures)));
    ResolvedComponentResult root = component(projectId(":app"), null, Set.of(resolvedEdge(mid)));

    Set<String> leaked = CheckCoverageIsolation.leakedProjects(root);
    assertEquals(Set.of(":core:testing"), leaked);

    CheckCoverageIsolation task = newTask();
    task.getLeakedProjects().put("releaseRuntimeClasspath", leaked);
    task.getLeakedModules().put("releaseRuntimeClasspath", Set.of());
    GradleException error = assertThrows(GradleException.class, task::check);
    assertEquals(
        "Shared test fixtures leaked into releaseRuntimeClasspath: [:core:testing]",
        error.getMessage());
  }

  @Test
  public void nonShippingTestRuntimesFailCheck() {
    ResolvedComponentResult jacoco = component(
        moduleId("org.jacoco", "org.jacoco.agent"),
        moduleVersion("org.jacoco", "org.jacoco.agent"),
        Set.of());
    ResolvedComponentResult robolectric = component(
        moduleId("org.robolectric", "robolectric"),
        moduleVersion("org.robolectric", "robolectric"),
        Set.of());
    ResolvedComponentResult manifest = component(
        moduleId("androidx.compose.ui", "ui-test-manifest"),
        moduleVersion("androidx.compose.ui", "ui-test-manifest"),
        Set.of());
    ResolvedComponentResult mid = component(
        projectId(":feature:desktop"),
        null,
        Set.of(resolvedEdge(jacoco), resolvedEdge(robolectric), resolvedEdge(manifest)));
    ResolvedComponentResult root = component(projectId(":app"), null, Set.of(resolvedEdge(mid)));

    Set<String> leaked = CheckCoverageIsolation.leakedModules(root);
    assertEquals(
        List.of(
            "androidx.compose.ui" + ":" + "ui-test-manifest",
            "org.jacoco" + ":" + "org.jacoco.agent",
            "org.robolectric" + ":" + "robolectric"),
        List.copyOf(leaked));

    CheckCoverageIsolation task = newTask();
    task.getLeakedProjects().put("minifiedRuntimeClasspath", Set.of());
    task.getLeakedModules().put("minifiedRuntimeClasspath", leaked);
    GradleException error = assertThrows(GradleException.class, task::check);
    assertTrue(error.getMessage().startsWith("Non-shipping test runtime leaked into minifiedRuntimeClasspath: "));
    assertTrue(error.getMessage().contains("org.jacoco" + ":" + "org.jacoco.agent"));
    assertTrue(error.getMessage().contains("org.robolectric" + ":" + "robolectric"));
    assertTrue(error.getMessage().contains("androidx.compose.ui" + ":" + "ui-test-manifest"));
  }

  @Test
  public void cyclicDependencyGraphsTerminateCleanly() {
    Set<DependencyResult> aDeps = new LinkedHashSet<>();
    Set<DependencyResult> bDeps = new LinkedHashSet<>();
    ResolvedComponentResult a = component(projectId(":a"), null, aDeps);
    ResolvedComponentResult b = component(projectId(":b"), null, bDeps);
    aDeps.add(resolvedEdge(b));
    bDeps.add(resolvedEdge(a));

    assertEquals(Set.of(), CheckCoverageIsolation.leakedProjects(a));
    assertEquals(Set.of(), CheckCoverageIsolation.leakedModules(a));
  }

  @Test
  public void unresolvedDependenciesFailClosed() {
    ResolvedComponentResult root =
        component(projectId(":app"), null, Set.of(unresolvedEdge("missing-artifact")));
    GradleException projectError =
        assertThrows(GradleException.class, () -> CheckCoverageIsolation.leakedProjects(root));
    assertTrue(projectError.getMessage().contains("Cannot resolve coverage isolation"));
    GradleException moduleError =
        assertThrows(GradleException.class, () -> CheckCoverageIsolation.leakedModules(root));
    assertTrue(moduleError.getMessage().contains("Cannot resolve coverage isolation"));
  }

  @Test
  public void emptyMapsAndMismatchedClasspathKeysFailClosed() {
    CheckCoverageIsolation bothEmpty = newTask();
    GradleException emptyError = assertThrows(GradleException.class, bothEmpty::check);
    assertTrue(emptyError.getMessage().contains("at least one configured runtime classpath"));

    CheckCoverageIsolation projectsEmpty = newTask();
    projectsEmpty.getLeakedModules().put("debugRuntimeClasspath", Set.of());
    GradleException projectsEmptyError = assertThrows(GradleException.class, projectsEmpty::check);
    assertTrue(projectsEmptyError.getMessage().contains("at least one configured runtime classpath"));

    CheckCoverageIsolation modulesEmpty = newTask();
    modulesEmpty.getLeakedProjects().put("debugRuntimeClasspath", Set.of());
    GradleException modulesEmptyError = assertThrows(GradleException.class, modulesEmpty::check);
    assertTrue(modulesEmptyError.getMessage().contains("at least one configured runtime classpath"));

    CheckCoverageIsolation mismatched = newTask();
    mismatched.getLeakedProjects().put("debugRuntimeClasspath", Set.of());
    mismatched.getLeakedModules().put("releaseRuntimeClasspath", Set.of());
    GradleException mismatchError = assertThrows(GradleException.class, mismatched::check);
    assertTrue(mismatchError.getMessage().contains("classpaths disagree"));
  }

  @Test
  public void realProjectResolutionDetectsSharedTestFixtures() throws Exception {
    Project root = ProjectBuilder.builder()
        .withName("root")
        .withProjectDir(temporary.newFolder("root"))
        .build();
    Project core = ProjectBuilder.builder()
        .withName("core")
        .withParent(root)
        .withProjectDir(temporary.newFolder("core"))
        .build();
    Project testing = ProjectBuilder.builder()
        .withName("testing")
        .withParent(core)
        .withProjectDir(temporary.newFolder("testing"))
        .build();
    testing.getPluginManager().apply("java-library");
    Project app = ProjectBuilder.builder()
        .withName("app")
        .withParent(root)
        .withProjectDir(temporary.newFolder("app"))
        .build();
    app.getPluginManager().apply("java-library");
    app.getDependencies().add("implementation", app.getDependencies().project(Map.of("path", ":core:testing")));

    ResolvedComponentResult resolved =
        app.getConfigurations().getByName("runtimeClasspath").getIncoming().getResolutionResult()
            .getRootComponent().get();
    assertEquals(Set.of(":core:testing"), CheckCoverageIsolation.leakedProjects(resolved));
  }

  private CheckCoverageIsolation newTask() {
    try {
      Project project = ProjectBuilder.builder()
          .withName("app")
          .withProjectDir(temporary.newFolder())
          .build();
      return project.getTasks().register("checkCoverageIsolation", CheckCoverageIsolation.class).get();
    } catch (Exception error) {
      throw new AssertionError(error);
    }
  }

  private static ProjectComponentIdentifier projectId(String path) {
    return (ProjectComponentIdentifier) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ProjectComponentIdentifier.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getProjectPath" -> path;
          case "getDisplayName" -> "project " + path;
          case "toString" -> path;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ComponentIdentifier moduleId(String group, String name) {
    String label = group + ":" + name;
    return (ComponentIdentifier) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ComponentIdentifier.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getDisplayName", "toString" -> label;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ModuleVersionIdentifier moduleVersion(String group, String name) {
    return (ModuleVersionIdentifier) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ModuleVersionIdentifier.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getGroup" -> group;
          case "getName" -> name;
          case "getVersion" -> "1.0.0";
          case "toString" -> group + ":" + name;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ResolvedComponentResult component(
      ComponentIdentifier id, ModuleVersionIdentifier version, Set<DependencyResult> dependencies) {
    return (ResolvedComponentResult) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ResolvedComponentResult.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getId" -> id;
          case "getModuleVersion" -> version;
          case "getDependencies" -> dependencies;
          case "toString" -> id.toString();
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static ResolvedDependencyResult resolvedEdge(ResolvedComponentResult selected) {
    return (ResolvedDependencyResult) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ResolvedDependencyResult.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getSelected" -> selected;
          case "toString" -> "edge->" + selected;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }

  private static UnresolvedDependencyResult unresolvedEdge(String displayName) {
    ComponentSelector selector = (ComponentSelector) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {ComponentSelector.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getDisplayName", "toString" -> displayName;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
    Throwable failure = new RuntimeException("resolution failed");
    return (UnresolvedDependencyResult) Proxy.newProxyInstance(
        CheckCoverageIsolationTest.class.getClassLoader(),
        new Class<?>[] {UnresolvedDependencyResult.class},
        (proxy, method, args) -> switch (method.getName()) {
          case "getRequested" -> selector;
          case "getFailure" -> failure;
          case "toString" -> "unresolved->" + displayName;
          case "equals" -> proxy == args[0];
          case "hashCode" -> System.identityHashCode(proxy);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }
}
