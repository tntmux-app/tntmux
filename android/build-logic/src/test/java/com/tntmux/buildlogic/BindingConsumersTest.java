package com.tntmux.buildlogic;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.attributes.Usage;
import org.gradle.api.plugins.jvm.JvmTestSuite;
import org.gradle.testfixtures.ProjectBuilder;
import org.gradle.testing.base.TestingExtension;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

/** Exercises plugin registration and real project dependency resolution without Android or repositories. */
public final class BindingConsumersTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  @Rule public final Timeout timeout = Timeout.seconds(30);

  @Test
  public void mainAccessIncludesTestDeclarations() throws IOException {
    Project consumer = fixture("main :consumer\n", false);
    addProject(consumer, "implementation", ":ffi");
    addProject(consumer, "testImplementation", ":ffi");
    check(consumer).check();
    assertTrue(check(consumer).getCompileClasspaths().get().get("testCompileClasspath"));
  }

  @Test
  public void testAccessDoesNotIncludeMainDeclarations() throws IOException {
    Project consumer = fixture("test :consumer\n", false);
    addProject(consumer, "implementation", ":ffi");
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains(":consumer:implementation cannot declare :ffi"));
  }

  @Test
  public void apiDeclarationsFailEvenForAnAllowedConsumer() throws IOException {
    Project consumer = fixture("main :consumer\n", false);
    addProject(consumer, "api", ":ffi");
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains("exports :ffi through [apiElements]"));
  }

  @Test
  public void lazyCustomCompileClasspathsCannotHideBindings() throws IOException {
    Project consumer = fixture("", false);
    consumer.getConfigurations().register("previewCompileClasspath", configuration -> {
      configuration.setCanBeConsumed(false);
      configuration.setCanBeResolved(true);
      addProject(consumer, configuration.getName(), ":ffi");
    });
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains(":consumer:previewCompileClasspath cannot declare :ffi"));
  }

  @Test
  public void apiElementsCannotInheritBindingsFromAnAllowedCustomBucket() throws IOException {
    Project consumer = fixture("main :consumer\n", false);
    var bucket = consumer.getConfigurations().create("bindings");
    consumer.getConfigurations().getByName("api").extendsFrom(bucket);
    addProject(consumer, "bindings", ":ffi");
    assertTrue(consumer.getConfigurations().getByName("apiElements").getAllDependencies()
        .withType(ProjectDependency.class).stream().anyMatch(dependency -> dependency.getPath().equals(":ffi")));
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains("exports :ffi through [apiElements]"));
  }

  @Test
  public void androidShapedApiElementsCannotExportBindings() throws IOException {
    Project consumer = fixture("main :consumer\n", false);
    var bindings = consumer.getConfigurations().create("bindings");
    consumer.getConfigurations().create("debugApiElements", configuration -> {
      configuration.setCanBeConsumed(true);
      configuration.setCanBeResolved(false);
      configuration.getAttributes().attribute(
          Usage.USAGE_ATTRIBUTE, consumer.getObjects().named(Usage.class, Usage.JAVA_API));
      configuration.extendsFrom(bindings);
    });
    addProject(consumer, "bindings", ":ffi");
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains("exports :ffi through [debugApiElements]"));
  }

  @Test
  public void unownedTestPrefixedBucketsCannotSupplyProductionRuntime() throws IOException {
    for (String name : new String[] {"testDormant", "testFakeRuntimeOnly"}) {
      Project consumer = fixture("test :consumer\n", false);
      var bucket = consumer.getConfigurations().create(name);
      consumer.getConfigurations().getByName("runtimeClasspath").extendsFrom(bucket);
      addProject(consumer, name, ":ffi");
      GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
      assertTrue(failure.getMessage().contains(":consumer:" + name + " cannot declare :ffi"));
    }
  }

  @Test
  public void registeredJvmSuitesWorkWithEitherPluginApplicationOrder() throws IOException {
    for (boolean bindingsFirst : new boolean[] {false, true}) {
      Project consumer = fixture("test :consumer\n", bindingsFirst);
      consumer.getExtensions().getByType(TestingExtension.class).getSuites()
          .register("smoke", JvmTestSuite.class).get();
      addProject(consumer, "smokeImplementation", ":ffi");
      // The fixture tests binding visibility: not a test framework or a repository.
      consumer.getConfigurations().getByName("smokeImplementation").getDependencies()
          .removeIf(dependency -> !(dependency instanceof ProjectDependency));
      check(consumer).check();
      assertTrue(check(consumer).getTestCompileClasspaths().get().contains("smokeCompileClasspath"));
      assertTrue(check(consumer).getCompileClasspaths().get().get("smokeCompileClasspath"));
    }
  }

  @Test
  public void registeredTestFixturesAndTestRuntimeDeclarationsUseTestPermissions() throws IOException {
    Project consumer = fixture("test :consumer\n", false);
    consumer.getPluginManager().apply("java-test-fixtures");
    addProject(consumer, "testFixturesImplementation", ":ffi");
    addProject(consumer, "testRuntimeOnly", ":ffi");
    check(consumer).check();
    assertTrue(check(consumer).getTestCompileClasspaths().get().contains("testFixturesCompileClasspath"));
    assertTrue(check(consumer).getCompileClasspaths().get().get("testFixturesCompileClasspath"));
  }

  @Test
  public void registeredTestConfigurationsInheritedByProductionRuntimeAreMain() throws IOException {
    Project consumer = fixture("test :consumer\n", false);
    consumer.getExtensions().getByType(TestingExtension.class).getSuites()
        .register("smoke", JvmTestSuite.class).get();
    consumer.getConfigurations().getByName("runtimeClasspath")
        .extendsFrom(consumer.getConfigurations().getByName("smokeImplementation"));
    addProject(consumer, "smokeImplementation", ":ffi");
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains(":consumer:smokeImplementation cannot declare :ffi"));
  }

  @Test
  public void actualTransitiveBindingVisibilityFailsForAnUnlistedConsumer() throws IOException {
    Project consumer = fixture("", false);
    Project facade = child(consumer.getRootProject(), "facade");
    facade.getPluginManager().apply("java-library");
    // Model a producer that exports bindings, without applying the consumer gate to it.
    addProject(facade, "api", ":ffi");
    addProject(consumer, "implementation", ":facade");
    GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
    assertTrue(failure.getMessage().contains("can see :ffi on its compile classpath"));
  }

  @Test
  public void allowancesMustBeRemovedAfterTheirLastUse() throws IOException {
    for (String scope : new String[] {"main", "test"}) {
      Project consumer = fixture(scope + " :consumer\n", false);
      GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
      assertTrue(failure.getMessage().contains("stale binding allowance entries"));
      assertTrue(failure.getMessage().contains("required for :consumer: []"));
    }
    check(fixture("", false)).check();
  }

  @Test
  public void mainAllowanceMustNarrowWhenOnlyTestsUseBindings() throws IOException {
    for (String configuration : new String[] {"testImplementation", "testRuntimeOnly"}) {
      Project consumer = fixture("main :consumer\n", false);
      addProject(consumer, configuration, ":ffi");
      GradleException failure = assertThrows(GradleException.class, () -> check(consumer).check());
      assertTrue(failure.getMessage().contains("stale binding allowance entries [main :consumer]"));
      assertTrue(failure.getMessage().contains("required for :consumer: [test :consumer]"));
      Project narrowed = fixture("test :consumer\n", false);
      addProject(narrowed, configuration, ":ffi");
      check(narrowed).check();
    }
  }

  @Test
  public void resolvedTransitiveBindingsKeepTheRequiredAllowance() throws IOException {
    Project consumer = fixture("main :consumer\n", false);
    Project facade = child(consumer.getRootProject(), "facade");
    facade.getPluginManager().apply("java-library");
    addProject(facade, "api", ":ffi");
    addProject(consumer, "implementation", ":facade");
    check(consumer).check();
    assertTrue(check(consumer).getBindingDeclarations().get().isEmpty());
    assertTrue(check(consumer).getCompileClasspaths().get().get("compileClasspath"));
  }

  private Project fixture(String allowance, boolean bindingsFirst) throws IOException {
    var directory = temporary.newFolder().toPath();
    Files.createDirectories(directory.resolve("gradle"));
    Files.writeString(directory.resolve("gradle/ffi-consumers.txt"), allowance);
    Project root = ProjectBuilder.builder().withName("root").withProjectDir(directory.toFile()).build();
    child(root, "ffi").getPluginManager().apply("java-library");
    Project consumer = child(root, "consumer");
    if (bindingsFirst) {
      consumer.getPluginManager().apply(BindingConsumersPlugin.class);
    }
    consumer.getPluginManager().apply("java-library");
    if (!bindingsFirst) {
      consumer.getPluginManager().apply(BindingConsumersPlugin.class);
    }
    return consumer;
  }

  private static Project child(Project root, String name) throws IOException {
    var directory = Files.createDirectories(root.getProjectDir().toPath().resolve(name));
    return ProjectBuilder.builder().withName(name).withParent(root)
        .withProjectDir(directory.toFile()).build();
  }

  private static void addProject(Project consumer, String configuration, String path) {
    var dependencies = consumer.getDependencies();
    dependencies.add(configuration, dependencies.project(Map.of("path", path)));
  }

  private static CheckBindingConsumers check(Project project) {
    return project.getTasks().named("checkBindingConsumers", CheckBindingConsumers.class).get();
  }
}
