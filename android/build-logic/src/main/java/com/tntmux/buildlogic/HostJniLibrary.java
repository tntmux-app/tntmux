package com.tntmux.buildlogic;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.process.ExecOperations;
import org.gradle.process.ExecResult;

/**
 * Builds a CMake project's shared library for this computer: termlib's JNI library, which the host tests load. The
 * library depends only on the sources and the toolchain this task declares, so another checkout's build of the same
 * sources comes from Gradle's build cache.
 */
@CacheableTask
public abstract class HostJniLibrary extends DefaultTask {
    // The build may depend only on what the task declares: no flags, paths, launcher, SDK, or toolchain file from
    // the environment.
    private static final List<String> UNSET = List.of("CFLAGS", "CXXFLAGS", "CPPFLAGS", "LDFLAGS",
            "CMAKE_TOOLCHAIN_FILE", "CMAKE_C_FLAGS", "CMAKE_CXX_FLAGS", "CMAKE_C_COMPILER_LAUNCHER",
            "CMAKE_CXX_COMPILER_LAUNCHER", "CPATH", "C_INCLUDE_PATH", "CPLUS_INCLUDE_PATH", "LIBRARY_PATH",
            "MACOSX_DEPLOYMENT_TARGET", "SDKROOT");

    /** Everything the library is built from: the CMake project and the sources and patches it reads. */
    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSources();

    /** The CMake project, one of {@link #getSources()}. */
    @Internal
    public abstract DirectoryProperty getProjectDirectory();

    /** The library's name in CMake: {@code jni_cb_term} builds {@code libjni_cb_term.so} or {@code .dylib}. */
    @Input
    public abstract Property<String> getLibrary();

    /**
     * What compiles it: the platform, CMake's version, the JDK, the C compiler's own version line and the C++ library
     * it links (on Linux the system's libstdc++, whose headers the NDK's clang compiles against).
     */
    @Input
    public abstract Property<String> getToolchain();

    @Internal
    public abstract Property<String> getCmake();

    @Internal
    public abstract Property<String> getNinja();

    @Internal
    public abstract Property<String> getCCompiler();

    @Internal
    public abstract Property<String> getCxxCompiler();

    /** The JDK whose JNI headers it compiles against. */
    @Internal
    public abstract Property<String> getJavaHome();

    @Internal
    public abstract Property<Integer> getJobs();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @Inject
    protected abstract ExecOperations getExec();

    @Inject
    protected abstract FileSystemOperations getFiles();

    @TaskAction
    public void build() {
        File work = new File(getTemporaryDir(), "cmake");
        getFiles().delete(spec -> spec.delete(work));
        run(List.of(getCmake().get(), "-S", getProjectDirectory().get().getAsFile().getAbsolutePath(),
                "-B", work.getAbsolutePath(), "-G", "Ninja", "-DCMAKE_BUILD_TYPE=Release",
                "-DCMAKE_MAKE_PROGRAM=" + getNinja().get(), "-DCMAKE_C_COMPILER=" + getCCompiler().get(),
                "-DCMAKE_CXX_COMPILER=" + getCxxCompiler().get(), "-DJAVA_HOME=" + getJavaHome().get()));
        run(List.of(getCmake().get(), "--build", work.getAbsolutePath(), "--parallel",
                String.valueOf(getJobs().get())));
        File built = new File(work, System.mapLibraryName(getLibrary().get()));
        if (!built.isFile()) {
            throw new GradleException("CMake built no " + built.getName() + " in " + work);
        }
        getFiles().sync(spec -> {
            spec.from(built);
            spec.into(getOutputDirectory());
        });
    }

    /** Runs a step quietly: its output appears only in the failure it causes. */
    private void run(List<String> command) {
        Map<String, String> environment = new HashMap<>(System.getenv());
        UNSET.forEach(environment::remove);
        environment.put("JAVA_HOME", getJavaHome().get());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ExecResult result = getExec().exec(spec -> {
            spec.commandLine(command);
            spec.setEnvironment(environment);
            spec.setStandardOutput(output);
            spec.setErrorOutput(output);
            spec.setIgnoreExitValue(true);
        });
        if (result.getExitValue() != 0) {
            throw new GradleException(String.join(" ", command) + " failed (exit " + result.getExitValue() + "):\n"
                    + output.toString(StandardCharsets.UTF_8));
        }
    }
}
