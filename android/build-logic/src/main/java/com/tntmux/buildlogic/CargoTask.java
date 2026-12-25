package com.tntmux.buildlogic;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    /** The Cargo workspace's root. */
    @Internal
    public abstract DirectoryProperty getWorkspace();

    @Inject
    protected abstract ExecOperations getExec();

    @Inject
    protected abstract FileSystemOperations getFiles();

    /** A command's output. */
    protected record Output(String stdout, String stderr) {}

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
