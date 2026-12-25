import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("tntmux.android-library")
    // Its host tests run under :coverageHost. Lint and the dependency analysis read it too.
    // scripts/ci/coverage-exclusions.json leaves its lines out of the coverage gate.
    id("tntmux.coverage")
    id("tntmux.robolectric")
    alias(libs.plugins.kotlin.compose)
    // hostJniLibrary: the native library built for this computer, which host tests load, termlib's
    // own among them (build-logic).
    id("tntmux.termlib-host")
}

abstract class PreparePatchedTermlibSources : DefaultTask() {
    @get:InputDirectory abstract val upstreamDirectory: DirectoryProperty
    @get:InputDirectory abstract val patchDirectory: DirectoryProperty
    @get:InputFile abstract val preparer: RegularFileProperty
    @get:InputFile abstract val patchTool: RegularFileProperty
    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty
    @get:Inject abstract val execOperations: ExecOperations

    @TaskAction
    fun prepare() {
        execOperations.exec {
            commandLine(
                "python3",
                preparer.get().asFile,
                "kotlin",
                upstreamDirectory.get().asFile,
                patchDirectory.get().asFile,
                outputDirectory.get().asFile,
            )
        }
    }
}

val preparePatchedTermlibSources =
    tasks.register<PreparePatchedTermlibSources>("preparePatchedTermlibSources") {
        upstreamDirectory.set(
            layout.projectDirectory.dir("../../third_party/termlib/lib/src/main/java"),
        )
        patchDirectory.set(layout.projectDirectory.dir("patches"))
        preparer.set(layout.projectDirectory.file("../../scripts/ci/termlib_sources.py"))
        patchTool.set(layout.projectDirectory.file("../../scripts/ci/patch_series.py"))
        outputDirectory.set(layout.buildDirectory.dir("generated/sources/termlib-patched/main"))
    }

android {
    namespace = "org.connectbot.terminal"
    ndkVersion = libs.versions.android.ndk.get()
    buildFeatures.compose = true
    // TerminalTestAccess, which termlib's tests and the other modules' tests read.
    testFixtures.enable = true

    defaultConfig {
        externalNativeBuild {
            cmake {}
        }
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("native/CMakeLists.txt")
            version = libs.versions.android.cmake.get()
        }
    }
}

androidComponents {
    onVariants(selector().all()) { variant ->
        variant.sources.kotlin?.addGeneratedSourceDirectory(
            preparePatchedTermlibSources,
            PreparePatchedTermlibSources::outputDirectory,
        )
    }
}

dependencies {
    api(libs.androidx.annotation)
    // Upstream IME uses SoftwareKeyboardControllerCompat (Google, Apache-2.0;
    // published 2026-09-23, vetted in docs/toolchain-pins.md).
    implementation(libs.androidx.core)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.ui.graphics)
    implementation(libs.kotlinx.coroutines.android)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.collection)
    implementation(libs.androidx.compose.foundation.layout)
    implementation(libs.androidx.compose.runtime.annotation)
    implementation(libs.androidx.compose.ui.geometry)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.runtime)
    testFixturesImplementation(platform(libs.androidx.compose.bom))
    testFixturesImplementation(libs.androidx.compose.runtime)
    testFixturesImplementation(libs.androidx.compose.ui.graphics)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric.annotations)
}
