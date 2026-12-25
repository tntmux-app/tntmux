package com.tntmux.buildlogic;

import java.util.HashSet;
import java.util.Set;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.SetProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/** Verifies direct and transitive binding visibility on resolved compile classpaths. */
@DisableCachingByDefault(because = "This check produces no output")
public abstract class CheckBindingConsumers extends DefaultTask {
  @Input
  public abstract Property<String> getConsumer();

  @Input
  public abstract SetProperty<String> getAllowance();

  @Input
  public abstract MapProperty<String, Boolean> getCompileClasspaths();

  @Input
  public abstract SetProperty<String> getTestCompileClasspaths();

  @Input
  public abstract SetProperty<String> getBindingDeclarations();

  @Input
  public abstract SetProperty<String> getBindingExports();

  @Input
  public abstract SetProperty<String> getMainConfigurations();

  @Input
  public abstract SetProperty<String> getTestConfigurations();

  @TaskAction
  public void check() {
    String consumer = getConsumer().get();
    var allowance = getAllowance().get();
    if (!getBindingExports().get().isEmpty()) {
      throw new GradleException(consumer + " exports :ffi through " + getBindingExports().get()
          + ". Use an app-owned interface to keep generated bindings contained.");
    }
    Set<String> usedScopes = new HashSet<>();
    for (String configuration : getBindingDeclarations().get()) {
      String scope = getTestConfigurations().get().contains(configuration)
          && !getMainConfigurations().get().contains(configuration) ? "test" : "main";
      checkDeclaration(allowance, scope, consumer, configuration);
      usedScopes.add(scope);
    }
    getCompileClasspaths().get().forEach((configuration, reachesBindings) -> {
      String scope = getTestCompileClasspaths().get().contains(configuration) ? "test" : "main";
      if (reachesBindings && !permits(allowance, scope, consumer)) {
        throw new GradleException(
            consumer + ":" + configuration + " can see :ffi on its compile classpath.");
      }
      if (reachesBindings) {
        usedScopes.add(scope);
      }
    });
    Set<String> required = usedScopes.contains("main") ? Set.of("main " + consumer)
        : usedScopes.contains("test") ? Set.of("test " + consumer) : Set.of();
    Set<String> stale = new HashSet<>(allowance);
    stale.removeIf(entry -> !entry.endsWith(" " + consumer) || required.contains(entry));
    if (!stale.isEmpty()) {
      throw new GradleException(
          "Remove stale binding allowance entries " + stale + "; required for " + consumer + ": " + required);
    }
  }

  static boolean permits(Set<String> allowance, String scope, String consumer) {
    return allowance.contains(scope + " " + consumer)
        || (scope.equals("test") && allowance.contains("main " + consumer));
  }

  static void checkDeclaration(
      Set<String> allowance, String scope, String consumer, String configuration) {
    if (!permits(allowance, scope, consumer) || configuration.endsWith("Api")
        || configuration.equals("api")) {
      throw new GradleException(
          consumer + ":" + configuration + " cannot declare :ffi."
              + " Use an app-owned interface to keep generated bindings contained.");
    }
  }
}
