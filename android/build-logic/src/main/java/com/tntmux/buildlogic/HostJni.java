package com.tntmux.buildlogic;

import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.attributes.Usage;

/** The JNI libraries built for this computer that the host tests load, as one project gives them to another. */
final class HostJni {
    /** The usage of a configuration that holds such libraries' directories. */
    static final String USAGE = "tntmux-host-jni";

    private HostJni() {
    }

    static void mark(Project project, Configuration configuration) {
        configuration.attributes(attributes ->
                attributes.attribute(Usage.USAGE_ATTRIBUTE, project.getObjects().named(Usage.class, USAGE)));
    }
}
