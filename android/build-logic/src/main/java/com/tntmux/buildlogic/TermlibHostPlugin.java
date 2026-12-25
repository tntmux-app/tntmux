package com.tntmux.buildlogic;

import com.android.build.api.dsl.LibraryExtension;
import com.android.build.api.variant.LibraryAndroidComponentsExtension;
import java.io.File;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.testing.Test;

/**
 * termlib's JNI library built for this computer, for host tests: the same patched sources as the Android build
 * ({@code native/termlib-native.cmake}), built by {@code host/CMakeLists.txt} with the CMake the Android build pins.
 * The NDK's clang compiles it on Linux, and Apple's clang (the Xcode Command Line Tools) on macOS. termlib's own host
 * tests find it on {@code java.library.path}, and other projects take its directory from the
 * {@code hostJniElements} configuration ({@link HostTestsPlugin}).
 */
public final class TermlibHostPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        project.getPluginManager().withPlugin("com.android.library", applied -> configure(project));
    }

    private static void configure(Project project) {
        ProviderFactory providers = project.getProviders();
        LibraryExtension android = project.getExtensions().getByType(LibraryExtension.class);
        LibraryAndroidComponentsExtension components =
                project.getExtensions().getByType(LibraryAndroidComponentsExtension.class);
        Provider<Directory> ndk = components.getSdkComponents().getNdkDirectory();
        Provider<String> cmakeVersion = providers.provider(() -> android.getExternalNativeBuild().getCmake().getVersion());
        Provider<String> cmakeBin = components.getSdkComponents().getSdkDirectory()
                .zip(cmakeVersion, (sdk, version) -> sdk.dir("cmake/" + version + "/bin").getAsFile().getPath());
        Provider<String> os = providers.systemProperty("os.name");
        Provider<String> cc = os.flatMap(name -> compiler(providers, ndk, name, "clang"));
        Provider<String> cxx = os.flatMap(name -> compiler(providers, ndk, name, "clang++"));
        Provider<String> javaHome = providers.systemProperty("java.home");
        Provider<String> toolchain = os
                .zip(providers.systemProperty("os.arch"), (name, arch) -> name + " " + arch)
                .zip(cmakeVersion, (platform, version) -> platform + "\ncmake " + version)
                .zip(providers.systemProperty("java.vendor"), (text, vendor) -> text + "\n" + vendor)
                .zip(providers.systemProperty("java.runtime.version"), (text, version) -> text + " " + version)
                .zip(cc.flatMap(path -> providers.exec(spec -> spec.commandLine(path, "--version"))
                        .getStandardOutput().getAsText()), (text, version) -> text + "\n" + version.lines()
                        .findFirst().orElse(""))
                .zip(cxx.flatMap(path -> providers.exec(spec -> spec.commandLine(path,
                        "-print-file-name=libstdc++.so")).getStandardOutput().getAsText()),
                        (text, library) -> text + "\n" + library.strip());

        Directory directory = project.getLayout().getProjectDirectory();
        File cpp = project.file("../../third_party/termlib/lib/src/main/cpp");
        TaskProvider<HostJniLibrary> library = project.getTasks().register("hostJniLibrary", HostJniLibrary.class,
                task -> {
                    task.setGroup("build");
                    task.setDescription("Builds termlib's JNI library for this computer, for the host tests.");
                    task.getSources().from(directory.dir("host"), directory.file("native/termlib-native.cmake"),
                            directory.dir("patches"), project.file("../../scripts/ci/termlib_sources.py"),
                            project.file("../../scripts/ci/patch_series.py"), cpp);
                    task.getProjectDirectory().set(directory.dir("host"));
                    task.getLibrary().set("jni_cb_term");
                    task.getToolchain().set(toolchain);
                    task.getCmake().set(cmakeBin.map(bin -> bin + "/cmake"));
                    task.getNinja().set(cmakeBin.map(bin -> bin + "/ninja"));
                    task.getCCompiler().set(cc);
                    task.getCxxCompiler().set(cxx);
                    task.getJavaHome().set(javaHome);
                    task.getJobs().set(project.getGradle().getStartParameter().getMaxWorkerCount());
                    task.getOutputDirectory().set(project.getLayout().getBuildDirectory().dir("host-jni"));
                });
        project.getTasks().withType(Test.class).configureEach(test -> test.getJvmArgumentProviders()
                .add(new LibraryPath(project.files(library.flatMap(HostJniLibrary::getOutputDirectory)))));
        Configuration elements = project.getConfigurations().create("hostJniElements", configuration -> {
            configuration.setCanBeConsumed(true);
            configuration.setCanBeResolved(false);
            configuration.setDescription("termlib's JNI library built for this computer, for host tests.");
        });
        HostJni.mark(project, elements);
        elements.getOutgoing().artifact(library.flatMap(HostJniLibrary::getOutputDirectory));
    }

    /** The host's compiler: the NDK's clang on Linux, as the Android build uses, and the Xcode one on macOS. */
    private static Provider<String> compiler(ProviderFactory providers, Provider<Directory> ndk, String os,
            String tool) {
        if (os.startsWith("Mac")) {
            return providers.provider(() -> "/usr/bin/" + tool);
        }
        if (os.startsWith("Linux")) {
            return ndk.map(directory -> directory.file("toolchains/llvm/prebuilt/linux-x86_64/bin/" + tool)
                    .getAsFile().getPath());
        }
        return providers.provider(() -> {
            throw new GradleException("The host tests' native library builds on Linux and macOS, not " + os);
        });
    }
}
