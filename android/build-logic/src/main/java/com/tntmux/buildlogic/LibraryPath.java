package com.tntmux.buildlogic;

import java.util.List;
import org.gradle.api.file.FileCollection;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.process.CommandLineArgumentProvider;

/** A JVM's {@code java.library.path}: directories of native libraries, which are the test's inputs. */
final class LibraryPath implements CommandLineArgumentProvider {
    private final FileCollection directories;

    LibraryPath(FileCollection directories) {
        this.directories = directories;
    }

    @InputFiles
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public FileCollection getDirectories() {
        return directories;
    }

    @Override
    public Iterable<String> asArguments() {
        return List.of("-Djava.library.path=" + directories.getAsPath());
    }
}
