package com.tntmux.buildlogic;

import java.util.List;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.InputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.process.CommandLineArgumentProvider;

/** A relocatable test input. Resolve the absolute path only for the worker's JVM command line. */
public abstract class RobolectricSdkPath implements CommandLineArgumentProvider {
    @InputDirectory
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract DirectoryProperty getDirectory();

    @Override
    public Iterable<String> asArguments() {
        return List.of("-Drobolectric.dependency.dir=" + getDirectory().get().getAsFile().getAbsolutePath());
    }
}
