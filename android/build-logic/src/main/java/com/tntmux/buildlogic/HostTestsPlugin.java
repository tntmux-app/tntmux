package com.tntmux.buildlogic;

import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.tasks.testing.Test;

/**
 * Host tests that load JNI libraries built for this computer: every {@link Test} task finds the libraries of the
 * projects the {@code hostJni} configuration names (dependencies { hostJni(project(":termlib")) }) on
 * {@code java.library.path}, and runs after they are built.
 */
public final class HostTestsPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        Configuration libraries = project.getConfigurations().create("hostJni", configuration -> {
            configuration.setCanBeConsumed(false);
            configuration.setCanBeResolved(true);
            configuration.setDescription("The projects whose JNI libraries, built for this computer, host tests load.");
        });
        HostJni.mark(project, libraries);
        project.getTasks().withType(Test.class).configureEach(test ->
                test.getJvmArgumentProviders().add(new LibraryPath(libraries)));
    }
}
