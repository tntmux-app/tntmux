package com.tntmux.buildlogic;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.DependencyResult;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/** Verifies that shipping runtime classpaths carry no shared test fixtures or test runtimes. */
@DisableCachingByDefault(because = "This check produces no output")
public abstract class CheckCoverageIsolation extends DefaultTask {
  private static final String SHARED_TEST_FIXTURES = ":core:testing";
  private static final Set<String> NON_SHIPPING_GROUPS = Set.of("org.jacoco", "org.robolectric");
  private static final String NON_SHIPPING_MODULE = "ui-test-manifest";

  @Input
  public abstract MapProperty<String, Set<String>> getLeakedProjects();

  @Input
  public abstract MapProperty<String, Set<String>> getLeakedModules();

  @TaskAction
  public void check() {
    Map<String, Set<String>> projectsByClasspath = new TreeMap<>(getLeakedProjects().get());
    Map<String, Set<String>> modulesByClasspath = new TreeMap<>(getLeakedModules().get());
    if (projectsByClasspath.isEmpty() || modulesByClasspath.isEmpty()) {
      throw new GradleException(
          "Coverage isolation check requires at least one configured runtime classpath");
    }
    if (!projectsByClasspath.keySet().equals(modulesByClasspath.keySet())) {
      throw new GradleException(
          "Coverage isolation classpaths disagree between projects "
              + projectsByClasspath.keySet()
              + " and modules "
              + modulesByClasspath.keySet());
    }
    projectsByClasspath.forEach((name, projects) -> {
      if (!projects.isEmpty()) {
        throw new GradleException("Shared test fixtures leaked into " + name + ": " + projects);
      }
    });
    modulesByClasspath.forEach((name, modules) -> {
      if (!modules.isEmpty()) {
        throw new GradleException("Non-shipping test runtime leaked into " + name + ": " + modules);
      }
    });
  }

  /** Returns any shared test-fixture project paths reachable from {@code root}. */
  public static Set<String> leakedProjects(ResolvedComponentResult root) {
    Set<String> leaked = new TreeSet<>();
    walk(root, new HashSet<>(), component -> {
      if (component.getId() instanceof ProjectComponentIdentifier project
          && SHARED_TEST_FIXTURES.equals(project.getProjectPath())) {
        leaked.add(project.getProjectPath());
      }
    });
    return new LinkedHashSet<>(leaked);
  }

  /** Returns any non-shipping test-runtime module coordinates reachable from {@code root}. */
  public static Set<String> leakedModules(ResolvedComponentResult root) {
    Set<String> leaked = new TreeSet<>();
    walk(root, new HashSet<>(), component -> {
      ModuleVersionIdentifier module = component.getModuleVersion();
      if (module != null
          && (NON_SHIPPING_GROUPS.contains(module.getGroup())
              || NON_SHIPPING_MODULE.equals(module.getName()))) {
        leaked.add(module.getGroup() + ":" + module.getName());
      }
    });
    return new LinkedHashSet<>(leaked);
  }

  private static void walk(
      ResolvedComponentResult component,
      Set<ResolvedComponentResult> visited,
      Consumer<ResolvedComponentResult> visitor) {
    if (!visited.add(component)) {
      return;
    }
    visitor.accept(component);
    for (DependencyResult edge : component.getDependencies()) {
      if (edge instanceof UnresolvedDependencyResult unresolved) {
        throw new GradleException(
            "Cannot resolve coverage isolation: " + edge.getRequested(), unresolved.getFailure());
      }
      if (edge instanceof ResolvedDependencyResult resolved) {
        walk(resolved.getSelected(), visited, visitor);
      }
    }
  }
}
