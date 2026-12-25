package com.tntmux.buildlogic;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * A Rust library cross-built for Android by cargo-ndk, one {@code <abi>/lib<library>.so} per ABI. It's the binary the
 * app ships, so Cargo's own fingerprints decide what's stale: the task always runs (its plugin says so), and a library
 * that didn't change isn't rewritten, so nothing after it repackages.
 */
@DisableCachingByDefault(because = "the shipped binary: Cargo decides what to rebuild")
public abstract class RustAndroidLibrary extends CargoTask {
    /** The ABIs to build, in cargo-ndk's names. */
    @Input
    public abstract ListProperty<String> getAbis();

    /** Cargo's arguments after cargo-ndk's own. */
    @Input
    public abstract ListProperty<String> getBuild();

    /** The library's name in Cargo: {@code tntmux_ffi} builds {@code libtntmux_ffi.so}. */
    @Input
    public abstract Property<String> getLibrary();

    /** The cargo-ndk version the build requires. */
    @Input
    public abstract Property<String> getCargoNdk();

    /** The NDK the module pins, which cargo-ndk builds with. */
    @Internal
    public abstract Property<String> getNdk();

    /**
     * The Android plugin's default native library directory. The task refuses to run while it exists, since anything
     * there would ship beside this task's library.
     */
    @Internal
    public abstract DirectoryProperty getDefaultJniLibs();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @TaskAction
    public void build() {
        File stale = getDefaultJniLibs().get().getAsFile();
        if (stale.exists()) {
            throw new GradleException(stale + " is left from an earlier build, and the app would package it beside "
                    + "the library Gradle builds: delete it.");
        }
        String install = "cargo install --locked cargo-ndk@" + getCargoNdk().get();
        String version;
        try {
            version = cargo(List.of("ndk", "--version"), Map.of()).stdout().strip();
        } catch (GradleException failed) {
            // Cargo's answer for a subcommand it can't find; anything else is its own failure.
            if (failed.getMessage().contains("no such command")) {
                throw new GradleException("The build needs cargo-ndk " + getCargoNdk().get() + ": " + install, failed);
            }
            throw failed;
        }
        if (!version.equals("cargo-ndk " + getCargoNdk().get())) {
            throw new GradleException("The build needs cargo-ndk " + getCargoNdk().get() + ", not " + version + ": "
                    + install);
        }
        File built = new File(getTemporaryDir(), "jniLibs");
        List<String> command = new ArrayList<>(List.of("ndk"));
        getAbis().get().forEach(abi -> command.addAll(List.of("-t", abi)));
        command.addAll(List.of("-o", built.getAbsolutePath()));
        command.addAll(getBuild().get());
        cargo(command, Map.of("ANDROID_NDK_HOME", getNdk().get()));

        File out = getOutputDirectory().get().getAsFile();
        String name = "lib" + getLibrary().get() + ".so";
        List<String> abis = getAbis().get();
        try {
            for (String abi : abis) {
                File from = new File(built, abi + "/" + name);
                if (!from.isFile()) {
                    throw new GradleException("cargo-ndk built no " + from);
                }
                File to = new File(out, abi + "/" + name);
                // Only a changed library is written, so the packaging after this task stays up to date.
                if (!to.isFile() || Files.mismatch(from.toPath(), to.toPath()) != -1) {
                    Files.createDirectories(to.getParentFile().toPath());
                    Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        // Only this build's ABIs and library: anything else here would ship too.
        for (File entry : listed(out)) {
            if (!abis.contains(entry.getName())) {
                getFiles().delete(spec -> spec.delete(entry));
                continue;
            }
            for (File file : listed(entry)) {
                if (!file.getName().equals(name)) {
                    getFiles().delete(spec -> spec.delete(file));
                }
            }
        }
    }

    private static List<File> listed(File directory) {
        File[] files = directory.listFiles();
        return files == null ? List.of() : Arrays.asList(files);
    }
}
