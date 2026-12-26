package com.tntmux.buildlogic;

import groovy.json.JsonSlurper;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.tasks.Internal;
import org.gradle.process.ExecOperations;
import org.gradle.process.ExecResult;

/**
 * A task that runs Cargo in the workspace, as a contributor's shell would: rustup's {@code cargo} from
 * {@code CARGO_HOME/bin} (or {@code ~/.cargo/bin}) before the one on {@code PATH}, with that directory first on its
 * {@code PATH}, since an IDE started from the desktop lacks the shell's. Cargo itself picks the target directory: the
 * workspace's {@code target/}, or {@code CARGO_TARGET_DIR}.
 */
public abstract class CargoTask extends DefaultTask {
    private static final String NON_CACHEABLE_MARKER = "non-cacheable-run.marker";

    // Environment variables that alter Cargo, rustc, or C/CMake outputs outside declared task inputs.
    private static final Set<String> DIRTY_RUST_ENV = Set.of(
            "RUSTFLAGS",
            "CARGO_ENCODED_RUSTFLAGS",
            "CARGO_BUILD_RUSTFLAGS",
            "CARGO_BUILD_TARGET",
            "RUSTC",
            "RUSTC_WRAPPER",
            "RUSTC_WORKSPACE_WRAPPER",
            "RUSTC_BOOTSTRAP",
            "RUSTUP_TOOLCHAIN",
            "CC",
            "CXX",
            "AR",
            "ARFLAGS",
            "RANLIB",
            "CFLAGS",
            "CXXFLAGS",
            "CPPFLAGS",
            "LDFLAGS",
            "CRATE_CC_NO_DEFAULTS");

    // Prefixes that alter Cargo, cargo-ndk, cc, CMake, pkg-config, or aws-lc-sys outputs.
    private static final List<String> DIRTY_RUST_ENV_PREFIXES = List.of(
            "CARGO_PROFILE_",
            "CARGO_NDK_",
            "CARGO_UNSTABLE_",
            "CARGO_CFG_",
            "AWS_LC_SYS_",
            "CC_",
            "CXX_",
            "AR_",
            "ARFLAGS_",
            "RANLIB_",
            "CFLAGS_",
            "CXXFLAGS_",
            "CPPFLAGS_",
            "LDFLAGS_",
            "TARGET_",
            "HOST_",
            "CMAKE_",
            "PKG_CONFIG",
            "OPENSSL_",
            "LIBCRYPTO_");

    private transient Boolean cachedCacheableRun;

    /** The Cargo workspace's root. */
    @Internal
    public abstract DirectoryProperty getWorkspace();

    @Inject
    protected abstract ExecOperations getExec();

    @Inject
    protected abstract FileSystemOperations getFiles();

    /** A command's output. */
    protected record Output(String stdout, String stderr) {}

    /**
     * Returns whether Cargo builds in this checkout's own {@code target/} regardless of environment or configuration
     * settings.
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

    /**
     * Returns whether the process environment has no Rust, Cargo, or C/CMake flag overrides that can alter outputs
     * outside this task's declared inputs.
     */
    public boolean hasCleanRustEnv() {
        return hasCleanRustEnv(System.getenv());
    }

    static boolean hasCleanRustEnv(Map<String, String> environment) {
        for (String key : environment.keySet()) {
            if (DIRTY_RUST_ENV.contains(key)) {
                return false;
            }
            if (key.startsWith("CARGO_TARGET_") && !key.equals("CARGO_TARGET_DIR")) {
                return false;
            }
            for (String prefix : DIRTY_RUST_ENV_PREFIXES) {
                if (key.startsWith(prefix)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns whether this invocation can safely participate in Gradle's up-to-date and build-cache checks. Memoized
     * per task instance so {@code cargo metadata} runs at most once per build.
     */
    public boolean isCacheableRun() {
        if (cachedCacheableRun == null) {
            cachedCacheableRun = computeCacheableRun();
        }
        return cachedCacheableRun;
    }

    /** Computes {@link #isCacheableRun()} without memoization; subclasses add task-specific guards here. */
    protected boolean computeCacheableRun() {
        return hasCleanRustEnv() && buildsInOwnTarget();
    }

    /** Returns whether existing local outputs may satisfy Gradle's up-to-date check for this run. */
    public boolean canBeUpToDate() {
        return !hasNonCacheableRunMarker() && isCacheableRun();
    }

    File nonCacheableRunMarker() {
        return new File(getTemporaryDir(), NON_CACHEABLE_MARKER);
    }

    boolean hasNonCacheableRunMarker() {
        return nonCacheableRunMarker().exists();
    }

    /**
     * Records a non-cacheable execution before invoking Cargo so even an interrupted dirty run blocks later
     * up-to-date reuse.
     */
    protected void beginCargoRun() {
        if (!isCacheableRun()) {
            Path marker = nonCacheableRunMarker().toPath();
            try {
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "non-cacheable\n", StandardCharsets.UTF_8);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /** Clears the non-cacheable marker only after a cacheable Cargo run finishes successfully. */
    protected void finishCargoRun() {
        if (isCacheableRun()) {
            try {
                Files.deleteIfExists(nonCacheableRunMarker().toPath());
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /** Runs {@code cargo} with these arguments, failing with its output if it fails. */
    protected Output cargo(List<String> arguments, Map<String, String> environment) {
        Map<String, String> merged = environment(environment);
        List<String> command = new ArrayList<>();
        command.add(executable("cargo", merged.get("PATH")));
        command.addAll(arguments);
        return exec(command, merged);
    }

    /** Runs a command in the workspace, with Cargo's own directory first on its {@code PATH}, failing with its output. */
    protected Output run(List<String> command, Map<String, String> environment) {
        return exec(command, environment(environment));
    }

    /** This build's environment with Cargo's directory first on its {@code PATH}, and these variables. */
    private static Map<String, String> environment(Map<String, String> environment) {
        Map<String, String> merged = new HashMap<>(System.getenv());
        File bin = cargoBin();
        if (bin.isDirectory()) {
            String path = merged.get("PATH");
            merged.put("PATH", path == null ? bin.getPath() : bin.getPath() + File.pathSeparator + path);
        }
        merged.putAll(environment);
        return merged;
    }

    /**
     * Where a command is on this {@code PATH}, or its bare name: the JVM looks a bare name up on its own {@code PATH},
     * which an IDE started from the desktop has without Cargo's directory.
     */
    private static String executable(String name, String path) {
        for (String directory : path == null ? new String[0] : path.split(File.pathSeparator)) {
            File candidate = new File(directory, name);
            if (candidate.isFile() && candidate.canExecute()) {
                return candidate.getPath();
            }
        }
        return name;
    }

    private Output exec(List<String> command, Map<String, String> merged) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        ExecResult result = getExec().exec(spec -> {
            spec.commandLine(command);
            spec.workingDir(getWorkspace().get().getAsFile());
            spec.setEnvironment(merged);
            spec.setStandardOutput(stdout);
            spec.setErrorOutput(stderr);
            spec.setIgnoreExitValue(true);
        });
        Output output = new Output(stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
        getLogger().info("{}\n{}", String.join(" ", command), output.stderr());
        if (result.getExitValue() != 0) {
            throw new GradleException(String.join(" ", command) + " failed (exit " + result.getExitValue() + "):\n"
                    + output.stderr() + failureDetail(output));
        }
        return output;
    }

    /** Where rustup and {@code cargo install} put their commands. */
    private static File cargoBin() {
        String home = System.getenv("CARGO_HOME");
        return new File(home != null ? home : System.getProperty("user.home") + "/.cargo", "bin");
    }

    /** What else a failed command's output says, beyond its standard error. */
    protected String failureDetail(Output output) {
        return output.stdout();
    }
}
