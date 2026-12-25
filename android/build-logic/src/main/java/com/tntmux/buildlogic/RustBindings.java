package com.tntmux.buildlogic;

import groovy.json.JsonSlurper;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

/**
 * The Kotlin bindings of a UniFFI library, generated in library mode from the metadata compiled into it, by the
 * {@code uniffi-bindgen} binary the crate builds with its {@code bindgen} feature (so the generator is the library's
 * own UniFFI version). The library is a development build for this computer: the bindings are the same for every
 * target. They depend only on the workspace's sources, manifests, lockfile, toolchain pin and Cargo configuration, so
 * another checkout's bindings of the same sources come from Gradle's build cache, without running Cargo. Its plugin
 * caches them only from a build in the checkout's own Cargo target: in a target that checkouts share, Cargo can take
 * another checkout's newer build of the library for this one's, whose sources it judges by their times.
 */
@CacheableTask
public abstract class RustBindings extends CargoTask {
    /** Everything the library is built from. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

    /** The workspace package. */
    @Input
    public abstract Property<String> getCrate();

    /** The library's name in Cargo: {@code tntmux_ffi} builds {@code libtntmux_ffi.so} or {@code .dylib}. */
    @Input
    public abstract Property<String> getLibrary();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    /**
     * Whether Cargo builds in this checkout's own {@code target/}, wherever its environment or configuration says to
     * build: only then are the bindings cached.
     */
    public boolean buildsInOwnTarget() {
        Output metadata = cargo(List.of("metadata", "--format-version", "1", "--no-deps", "--offline"), Map.of());
        Object target = ((Map<?, ?>) new JsonSlurper().parseText(metadata.stdout())).get("target_directory");
        try {
            return target instanceof String path && new File(path).getCanonicalFile()
                    .equals(new File(getWorkspace().get().getAsFile(), "target").getCanonicalFile());
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    @TaskAction
    public void generate() {
        Output build = cargo(List.of("build", "--locked", "--message-format=json-render-diagnostics",
                "-p", getCrate().get(), "--lib", "--bin", "uniffi-bindgen", "--features", "bindgen"), Map.of());
        List<Map<String, Object>> messages = messages(build.stdout());
        String library = artifact(messages, getLibrary().get(), "cdylib");
        String bindgen = artifact(messages, "uniffi-bindgen", "bin");
        File out = getOutputDirectory().get().getAsFile();
        getFiles().delete(spec -> spec.delete(out));
        // UniFFI reads the crate's uniffi.toml through cargo metadata, so Cargo is on its PATH too.
        run(List.of(bindgen, "generate", "--library", library, "--language", "kotlin", "--no-format",
                "--out-dir", out.getAbsolutePath()), Map.of());
        try (Stream<Path> files = Files.walk(out.toPath())) {
            if (files.noneMatch(path -> path.toString().endsWith(".kt"))) {
                throw new GradleException("UniFFI generated no Kotlin from " + library);
            }
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    /** A failed build's compiler messages, which Cargo gives on standard output. */
    @Override
    protected String failureDetail(Output output) {
        StringBuilder rendered = new StringBuilder();
        for (Map<String, Object> message : messages(output.stdout())) {
            if ("compiler-message".equals(message.get("reason"))
                    && message.get("message") instanceof Map<?, ?> diagnostic
                    && diagnostic.get("rendered") instanceof String text) {
                rendered.append(text);
            }
        }
        return rendered.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> messages(String stdout) {
        JsonSlurper json = new JsonSlurper();
        List<Map<String, Object>> messages = new ArrayList<>();
        stdout.lines().filter(line -> line.startsWith("{"))
                .forEach(line -> messages.add((Map<String, Object>) json.parseText(line)));
        return messages;
    }

    /** The one file Cargo reports building for this target: the library's shared library, or the binary. */
    private static String artifact(List<Map<String, Object>> messages, String name, String kind) {
        List<String> found = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            if (!"compiler-artifact".equals(message.get("reason"))
                    || !(message.get("target") instanceof Map<?, ?> target) || !name.equals(target.get("name"))) {
                continue;
            }
            if (kind.equals("bin") && target.get("kind") instanceof List<?> kinds && kinds.contains("bin")
                    && message.get("executable") instanceof String executable) {
                found.add(executable);
            } else if (kind.equals("cdylib") && target.get("crate_types") instanceof List<?> types
                    && types.contains("cdylib") && message.get("filenames") instanceof List<?> files) {
                for (Object file : files) {
                    if (file instanceof String path && path.matches(".*\\.(so|dylib|dll)")) {
                        found.add(path);
                    }
                }
            }
        }
        if (found.size() != 1 || !new File(found.get(0)).isFile()) {
            throw new GradleException("Cargo reported " + found.size() + " built " + kind + " files for " + name
                    + ", not one: " + found);
        }
        return found.get(0);
    }
}
