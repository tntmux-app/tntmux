package com.tntmux.buildlogic;

import com.android.build.api.variant.ApplicationAndroidComponentsExtension;
import com.android.build.api.variant.LibraryAndroidComponentsExtension;
import com.android.build.api.variant.Variant;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import kotlin.Unit;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.artifacts.result.UnresolvedDependencyResult;
import org.gradle.api.attributes.Usage;
import org.gradle.api.plugins.jvm.JvmTestSuite;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.testing.base.TestingExtension;

/**
 * Checks binding declarations and registered Gradle compile configurations.
 * Detached configurations and file dependencies on another project's build output have no
 * project component in this graph.
 */
public final class BindingConsumersPlugin implements Plugin<Project> {
  private static final String BINDINGS = ":ffi";

  @Override
  public void apply(Project project) {
    String consumer = project.getPath();
    if (BINDINGS.equals(consumer)) {
      return;
    }
    var allowanceFile =
        project.getIsolated().getRootProject().getProjectDirectory().file("gradle/ffi-consumers.txt");
    var allowance = project.getProviders().fileContents(allowanceFile).getAsText().map(text ->
        Set.copyOf(text.lines().filter(line -> !line.isBlank()).toList()));

    var check = project.getTasks().register("checkBindingConsumers", CheckBindingConsumers.class,
        task -> {
          task.getConsumer().set(consumer);
          task.getAllowance().set(allowance);
          task.getCompileClasspaths().convention(Map.of());
          task.getTestCompileClasspaths().convention(Set.of());
          task.getBindingDeclarations().convention(Set.of());
          task.getBindingExports().convention(Set.of());
          task.getMainConfigurations().convention(Set.of());
          task.getTestConfigurations().convention(Set.of());
        });
    registerTestClasspaths(project, check);
    // Selecting the check realizes registered configurations, including lazy custom compile
    // classpaths. Keep resolution providers as task inputs so execution needs no Project access.
    check.configure(task -> project.getConfigurations().all(configuration -> {
      String name = configuration.getName();
      configuration.getDependencies().withType(ProjectDependency.class).all(dependency -> {
        if (!BINDINGS.equals(dependency.getPath())) {
          return;
        }
        // Android source-set ownership is known after variants are finalized.
        task.getBindingDeclarations().add(name);
      });
      var usage = configuration.getAttributes().getAttribute(Usage.USAGE_ATTRIBUTE);
      if (configuration.isCanBeConsumed() && usage != null && Usage.JAVA_API.equals(usage.getName())) {
        configuration.getAllDependencies().withType(ProjectDependency.class).all(dependency -> {
          if (BINDINGS.equals(dependency.getPath())) {
            task.getBindingExports().add(name);
          }
        });
      }
      if (configuration.isCanBeResolved()
          && name.toLowerCase(Locale.ROOT).endsWith("compileclasspath")) {
        var reachesBindings = configuration.getIncoming().getResolutionResult().getRootComponent()
            .map(BindingConsumersPlugin::reachesBindings);
        task.getCompileClasspaths().put(name, reachesBindings);
      }
    }));
  }

  private static void registerTestClasspaths(
      Project project, TaskProvider<CheckBindingConsumers> check) {
    project.getPluginManager().withPlugin("com.android.application",
        plugin -> AndroidClasspaths.register(project, check));
    project.getPluginManager().withPlugin("com.android.library",
        plugin -> AndroidClasspaths.register(project, check));
    project.getPluginManager().withPlugin("java", plugin -> {
      var main = project.getExtensions().getByType(SourceSetContainer.class).getByName("main");
      var compile = project.getConfigurations().getByName(main.getCompileClasspathConfigurationName());
      var runtime = project.getConfigurations().getByName(main.getRuntimeClasspathConfigurationName());
      check.configure(task -> {
        task.getMainConfigurations().addAll(hierarchy(compile));
        task.getMainConfigurations().addAll(hierarchy(runtime));
      });
    });
    project.getPluginManager().withPlugin("jvm-test-suite", plugin ->
        project.getExtensions().getByType(TestingExtension.class).getSuites()
            .withType(JvmTestSuite.class).configureEach(suite ->
                registerJvmTestSources(suite.getSources(), check)));
    project.getPluginManager().withPlugin("java-test-fixtures", plugin -> {
      var fixtures = project.getExtensions().getByType(SourceSetContainer.class)
          .getByName("testFixtures");
      registerJvmTestSources(fixtures, check);
    });
  }

  private static void registerJvmTestSources(
      SourceSet sources, TaskProvider<CheckBindingConsumers> check) {
    check.configure(task -> task.getTestConfigurations().addAll(declarations(sources)));
    String name = sources.getCompileClasspathConfigurationName();
    check.configure(task -> task.getTestCompileClasspaths().add(name));
  }

  private static Set<String> declarations(SourceSet sources) {
    return Set.of(sources.getImplementationConfigurationName(),
        sources.getCompileOnlyConfigurationName(), sources.getRuntimeOnlyConfigurationName());
  }

  private static Set<String> hierarchy(Configuration configuration) {
    Set<String> names = new HashSet<>();
    configuration.getHierarchy().forEach(parent -> names.add(parent.getName()));
    return names;
  }

  // Keep Android API types lazy: JVM projects can apply this plugin without AGP on their classpath.
  // The maintained integration fixture exercises main, unit, device, and fixture component scopes.
  private static final class AndroidClasspaths {
    static void register(Project project, TaskProvider<CheckBindingConsumers> check) {
      var application = project.getExtensions().findByType(ApplicationAndroidComponentsExtension.class);
      if (application != null) {
        application.onVariants(application.selector().all(), variant -> {
          registerVariant(variant, check);
          return Unit.INSTANCE;
        });
      } else {
        var library = project.getExtensions().getByType(LibraryAndroidComponentsExtension.class);
        library.onVariants(library.selector().all(), variant -> {
          registerVariant(variant, check);
          return Unit.INSTANCE;
        });
      }
    }

    private static void registerVariant(Variant variant, TaskProvider<CheckBindingConsumers> check) {
      check.configure(task -> {
        task.getMainConfigurations().addAll(hierarchy(variant.getCompileConfiguration()));
        task.getMainConfigurations().addAll(hierarchy(variant.getRuntimeConfiguration()));
        for (var component : variant.getNestedComponents()) {
          task.getTestConfigurations().addAll(hierarchy(component.getCompileConfiguration()));
          task.getTestConfigurations().addAll(hierarchy(component.getRuntimeConfiguration()));
          task.getTestCompileClasspaths().add(component.getCompileConfiguration().getName());
        }
      });
    }
  }

  private static boolean reachesBindings(ResolvedComponentResult root) {
    return reachesBindings(root, new HashSet<>());
  }

  private static boolean reachesBindings(
      ResolvedComponentResult component, Set<ResolvedComponentResult> visited) {
    if (!visited.add(component)) {
      return false;
    }
    if (component.getId() instanceof ProjectComponentIdentifier project
        && BINDINGS.equals(project.getProjectPath())) {
      return true;
    }
    for (var edge : component.getDependencies()) {
      if (edge instanceof UnresolvedDependencyResult unresolved) {
        throw new GradleException(
            "Cannot resolve binding visibility: " + edge.getRequested(), unresolved.getFailure());
      }
      if (edge instanceof ResolvedDependencyResult resolved
          && reachesBindings(resolved.getSelected(), visited)) {
        return true;
      }
    }
    return false;
  }
}
