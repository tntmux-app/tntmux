package com.tntmux.buildlogic;

import com.android.build.api.dsl.LibraryExtension;
import com.android.build.api.variant.LibraryAndroidComponentsExtension;
import com.android.build.api.variant.LibraryVariant;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import org.gradle.api.GradleException;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.provider.Provider;
import org.gradle.api.provider.ProviderFactory;
import org.gradle.api.tasks.TaskProvider;

/**
 * A module's Rust library and its Kotlin bindings, built from the Cargo workspace by Gradle, as {@code
 * rust-library.properties} in the module describes them: the bindings ({@link RustBindings}) join each variant's
 * Kotlin sources, and the library cross-built by cargo-ndk ({@link RustAndroidLibrary}) its native libraries. A
 * release builds every ABI; a debuggable variant built from Android Studio builds only the device's, when the
 * library supports it, as the Android plugin does for CMake. cargo-ndk builds with the module's pinned NDK.
 */
public final class RustLibraryPlugin implements Plugin<Project> {
    /** Android Studio's ABIs for the device it builds for, most preferred first. */
    private static final String INJECTED_ABI = "android.injected.build.abi";

    @Override
    public void apply(Project project) {
        project.getPluginManager().withPlugin("com.android.library", applied -> configure(project));
    }

    private static void configure(Project project) {
        ProviderFactory providers = project.getProviders();
        Directory module = project.getLayout().getProjectDirectory();
        Properties settings = new Properties();
        try {
            settings.load(new StringReader(providers.fileContents(module.file("rust-library.properties"))
                    .getAsText().get()));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        String crate = setting(settings, "crate");
        String library = setting(settings, "library");
        List<String> abis = Arrays.asList(setting(settings, "abis").split("\\s+"));
        List<String> build = Arrays.asList(setting(settings, "build").split("\\s+"));
        String cargoNdk = setting(settings, "cargoNdk");

        Directory workspace = module.dir("../..");
        LibraryExtension android = project.getExtensions().getByType(LibraryExtension.class);
        LibraryAndroidComponentsExtension components =
                project.getExtensions().getByType(LibraryAndroidComponentsExtension.class);
        Provider<String> ndk = components.getSdkComponents().getNdkDirectory()
                .map(directory -> directory.getAsFile().getAbsolutePath());
        Provider<String> hostPlatform = providers.systemProperty("os.name")
                .zip(providers.systemProperty("os.arch"), (name, arch) -> name + " " + arch);
        Provider<Boolean> distribution = providers.gradleProperty("tntmuxDistributionVersion")
                .map(any -> true).orElse(false);
        Provider<String> injected = providers.gradleProperty(INJECTED_ABI);
        components.onVariants(components.selector().all(), variant -> {
            String suffix = capitalized(variant.getName());
            String ndkVersion = android.getNdkVersion();
            if (ndkVersion == null || ndkVersion.isBlank()) {
                throw new GradleException(project.getPath() + " must pin android.ndkVersion for Rust builds");
            }
            TaskProvider<RustBindings> bindings = project.getTasks().register("rustBindings" + suffix,
                    RustBindings.class, task -> {
                        task.setDescription("Generates the Kotlin bindings of " + crate + "'s library.");
                        task.getWorkspace().set(workspace);
                        addWorkspaceSources(task.getSources(), workspace);
                        task.getCrate().set(crate);
                        task.getLibrary().set(library);
                        configureBindingsCaching(task);
                    });
            variant.getSources().getKotlin().addGeneratedSourceDirectory(bindings, RustBindings::getOutputDirectory);

            Directory defaultJniLibs = module.dir("src/main/jniLibs");
            TaskProvider<RustAndroidLibrary> native_ = project.getTasks().register("rustJniLibs" + suffix,
                    RustAndroidLibrary.class, task -> {
                        task.setDescription("Cross-builds " + crate + "'s library for Android with cargo-ndk.");
                        task.getWorkspace().set(workspace);
                        addWorkspaceSources(task.getSources(), workspace);
                        task.getAbis().set(variantAbis(variant, abis, injected));
                        task.getBuild().set(build);
                        task.getLibrary().set(library);
                        task.getCargoNdk().set(cargoNdk);
                        task.getNdkVersion().set(ndkVersion);
                        task.getHostPlatform().set(hostPlatform);
                        task.getStaleJniLibs().from(project.fileTree(defaultJniLibs));
                        task.getNdk().set(ndk);
                        task.getDefaultJniLibs().set(defaultJniLibs);
                        configureNativeCaching(task, distribution);
                    });
            variant.getSources().getJniLibs().addGeneratedSourceDirectory(native_,
                    RustAndroidLibrary::getOutputDirectory);
        });
    }

    /** Wires the workspace files that Rust tasks depend on for content-addressed caching. */
    static void addWorkspaceSources(ConfigurableFileCollection sources, Directory workspace) {
        sources.from(
                workspace.dir("crates"),
                workspace.dir("third_party/crates"),
                workspace.file("Cargo.toml"),
                workspace.file("Cargo.lock"),
                workspace.file("rust-toolchain.toml"),
                workspace.dir(".cargo"));
    }

    /** Configures up-to-date and build-cache predicates for {@link RustBindings}. */
    static void configureBindingsCaching(RustBindings task) {
        task.getOutputs().upToDateWhen(any -> ((RustBindings) any).canBeUpToDate());
        task.getOutputs().cacheIf(
                "Cargo builds in the checkout's own target with a clean environment",
                any -> ((RustBindings) any).isCacheableRun());
    }

    /** Configures up-to-date and build-cache predicates for {@link RustAndroidLibrary}. */
    static void configureNativeCaching(RustAndroidLibrary task, Provider<Boolean> distribution) {
        task.getDistributionBuild().set(distribution);
        task.getOutputs().upToDateWhen(any -> ((RustAndroidLibrary) any).canBeUpToDate());
        task.getOutputs().cacheIf(
                "Cargo builds in the checkout's own target for a non-distribution build with a clean environment",
                any -> ((RustAndroidLibrary) any).isCacheableRun());
    }

    /** Every supported ABI, or for a debuggable variant from Android Studio the first of the device's it supports. */
    private static Provider<List<String>> variantAbis(LibraryVariant variant, List<String> supported,
            Provider<String> injected) {
        if (!variant.getDebuggable()) {
            return injected.map(any -> supported).orElse(supported);
        }
        return injected.map(list -> Arrays.stream(list.split(",")).map(String::strip).filter(supported::contains)
                .findFirst().map(List::of).orElse(supported)).orElse(supported);
    }

    private static String setting(Properties settings, String name) {
        String value = settings.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new GradleException("rust-library.properties has no " + name);
        }
        return value.strip();
    }

    private static String capitalized(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
