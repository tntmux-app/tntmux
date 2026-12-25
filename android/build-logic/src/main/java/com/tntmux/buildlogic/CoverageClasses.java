package com.tntmux.buildlogic;

import javax.inject.Inject;
import org.gradle.api.file.ArchiveOperations;
import org.gradle.api.file.Directory;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Sync;

/** Stages the original project bytecode published by AGP, regardless of its container. */
public abstract class CoverageClasses extends Sync {
    @Inject
    protected abstract ArchiveOperations getArchives();

    public void includeCompiledClasses() {
        ArchiveOperations archives = getArchives();
        from(getCompiledDirectories());
        from(getCompiledJars().map(jars -> jars.stream().map(archives::zipTree).toList()));
        include("**/*.class");
    }

    // Sync's source property already tracks these inputs.
    @Internal
    public abstract ListProperty<RegularFile> getCompiledJars();

    @Internal
    public abstract ListProperty<Directory> getCompiledDirectories();
}
