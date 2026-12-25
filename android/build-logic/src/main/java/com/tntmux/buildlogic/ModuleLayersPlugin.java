package com.tntmux.buildlogic;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ProjectDependency;

/**
 * Checks the module layers that ARCHITECTURE.md's module map states, once every project is evaluated, so every
 * build fails on a dependency that breaks them. Applied to the root project, it reads each module's shipped
 * dependencies on other modules: those declared on any configuration behind a main compile or runtime classpath
 * (each build type's, or the JVM's), but not the tests' or the test fixtures'. Tests may reach any module but a
 * feature, since {@code ModuleConventions} refuses a dependency on a feature anywhere outside :app.
 */
public final class ModuleLayersPlugin implements Plugin<Project> {
  /** The layers, from the top, each matching its modules' paths. ARCHITECTURE.md's module map states the same. */
  static final List<Pattern> LAYERS =
      List.of(
          Pattern.compile(":app|:app:smoke|:core:testing"),
          Pattern.compile(":feature:[a-z]+"),
          Pattern.compile(":terminal:engine|:diagnostics"),
          Pattern.compile(":core:[a-z]+|:terminal:input"),
          Pattern.compile(":programs|:termlib|:ffi"));

  /** The layer whose modules don't depend on each other: the app, its smoke, and the test fixtures. */
  static final Set<Integer> SEPARATE = Set.of(0);

  /** Program plugins read only the screen and tmux's state, so nothing they reach may reach the native client. */
  static final Map<String, String> UNREACHABLE = Map.of(":programs", ":ffi");

  /** A main classpath: the JVM's, or a build type's (debugCompileClasspath), but not a test's or test fixtures'. */
  static final Pattern MAIN_CLASSPATH = Pattern.compile("(?:compile|runtime|[a-z]+Compile|[a-z]+Runtime)Classpath");

  static boolean shipped(String configuration) {
    return MAIN_CLASSPATH.matcher(configuration).matches()
        && !configuration.startsWith("test")
        && !configuration.contains("Test")
        && !configuration.contains("Fixtures");
  }

  /** How a dependency on a module's test fixtures appears among the edges. */
  static String testFixtures(String path) {
    return "testFixtures(" + path + ")";
  }

  @Override
  public void apply(Project root) {
    root.getGradle()
        .projectsEvaluated(
            gradle -> {
              List<String> found = violations(edges(root));
              if (!found.isEmpty()) {
                throw new GradleException(
                    "The module layers (ARCHITECTURE.md's module map, and ModuleLayersPlugin) refuse:\n  "
                        + String.join("\n  ", found));
              }
            });
  }

  /**
   * Each module's shipped dependencies on other modules, by path, or as {@link #testFixtures} for a dependency on a
   * module's test fixtures. A project with no main classpath, such as the root, isn't a module.
   */
  static Map<String, Set<String>> edges(Project root) {
    Map<String, Set<String>> edges = new TreeMap<>();
    for (Project project : root.getAllprojects()) {
      Set<Configuration> declared = new LinkedHashSet<>();
      for (Configuration classpath : project.getConfigurations()) {
        if (shipped(classpath.getName())) {
          declared.addAll(classpath.getHierarchy());
        }
      }
      if (declared.isEmpty()) {
        continue;
      }
      Set<String> targets = new TreeSet<>();
      for (Configuration configuration : declared) {
        configuration.getDependencies().withType(ProjectDependency.class).all(d -> targets.add(target(d)));
      }
      edges.put(project.getPath(), targets);
    }
    return edges;
  }

  private static String target(ProjectDependency dependency) {
    boolean fixtures =
        dependency.getCapabilitySelectors().stream().anyMatch(s -> s.getDisplayName().contains("test-fixtures"));
    return fixtures ? testFixtures(dependency.getPath()) : dependency.getPath();
  }

  /** The dependencies that break the layers, each with the rule it breaks. */
  static List<String> violations(Map<String, Set<String>> edges) {
    List<String> found = new ArrayList<>();
    edges.forEach(
        (from, targets) -> {
          if (layer(from) < 0) {
            found.add(from + " is in no layer. Add it to one, here and in the module map.");
            return;
          }
          for (String to : targets) {
            if (to.startsWith("testFixtures(")) {
              found.add(from + " -> " + to + ": shipped code doesn't depend on test fixtures.");
              continue;
            }
            int source = layer(from);
            int target = layer(to);
            String edge = from + " -> " + to;
            if (target < 0) {
              found.add(edge + ": " + to + " is in no layer. Add it to one, here and in the module map.");
            } else if (target < source) {
              found.add(edge + ": a module depends only on its own layer or lower ones.");
            } else if (target == source && SEPARATE.contains(source)) {
              found.add(edge + ": modules in this layer don't depend on each other.");
            }
          }
        });
    UNREACHABLE.forEach(
        (from, to) -> {
          if (reach(edges, from).contains(to)) {
            found.add(from + " reaches " + to + ": program plugins read only the screen and tmux's state.");
          }
        });
    return found;
  }

  private static int layer(String path) {
    for (int i = 0; i < LAYERS.size(); i++) {
      if (LAYERS.get(i).matcher(path).matches()) {
        return i;
      }
    }
    return -1;
  }

  private static Set<String> reach(Map<String, Set<String>> edges, String from) {
    Set<String> reached = new TreeSet<>();
    Deque<String> next = new ArrayDeque<>(edges.getOrDefault(from, Set.of()));
    while (!next.isEmpty()) {
      String path = next.pop();
      if (reached.add(path)) {
        next.addAll(edges.getOrDefault(path, Set.of()));
      }
    }
    return reached;
  }
}
