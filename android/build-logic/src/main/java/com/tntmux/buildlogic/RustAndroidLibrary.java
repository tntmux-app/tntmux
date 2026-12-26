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
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/**
 * Cross-builds a Rust library for Android with cargo-ndk, producing one {@code <abi>/lib<library>.so} per ABI. Its
 * outputs depend on the workspace's Rust sources, manifests, lockfile, toolchain pin, Cargo configuration, target
 * ABIs, Cargo arguments, cargo-ndk version, NDK version, and host platform. Its plugin caches and skips runs only for
 * non-distribution builds in the checkout's own Cargo target with a clean environment and no stale
 * {@code src/main/jniLibs} directory. When the task runs, an unchanged library isn't rewritten so downstream
 * packaging stays up to date.
 */
@CacheableTask
public abstract class RustAndroidLibrary extends CargoTask {
    /** Everything the library builds from. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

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

    /** The pinned NDK version from the Android library module (never the local NDK path). */
    @Input
    public abstract Property<String> getNdkVersion();

    /** The host OS and architecture that runs the NDK toolchain. */
    @Input
    public abstract Property<String> getHostPlatform();

    /**
     * Any stray files under {@code src/main/jniLibs}. Tracking a file tree instead of an optional input directory
     * avoids Gradle 9's missing-directory failure while forcing a cache miss if files appear there.
     */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getStaleJniLibs();

    /** The NDK directory the module pins, which cargo-ndk builds with. */
    @Internal
    public abstract Property<String> getNdk();

    /**
     * The Android plugin's default native library directory. The task refuses to run while it exists, since anything
     * there would ship beside this task's library.
     */
    @Internal
    public abstract DirectoryProperty getDefaultJniLibs();

    /** Whether this invocation builds a distribution APK (never reuses or populates cached outputs). */
    @Internal
    public abstract Property<Boolean> getDistributionBuild();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    /** Returns whether the module's default {@code src/main/jniLibs} directory currently exists on disk. */
    boolean hasStaleJniLibs() {
        return getDefaultJniLibs().isPresent() && getDefaultJniLibs().get().getAsFile().exists();
    }

    @Override
    protected boolean computeCacheableRun() {
        return !getDistributionBuild().getOrElse(false)
                && !hasStaleJniLibs()
                && super.computeCacheableRun();
    }

    @TaskAction
    public void build() {
        File stale = getDefaultJniLibs().get().getAsFile();
        if (stale.exists()) {
            throw new GradleException(stale + " is left from an earlier build, and the app would package it beside "
                    + "the library Gradle builds: delete it.");
        }
        beginCargoRun();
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
        finishCargoRun();
    }

    private static List<File> listed(File directory) {
        File[] files = directory.listFiles();
        return files == null ? List.of() : Arrays.asList(files);
    }
}
