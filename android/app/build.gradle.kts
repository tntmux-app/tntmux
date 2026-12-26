import com.tntmux.buildlogic.CheckCoverageIsolation
import groovy.json.JsonSlurper
import java.io.StringReader
import java.util.Properties

plugins {
    id("tntmux.android-application")
    id("tntmux.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("tntmux.robolectric")
    id("tntmux.host-tests")
}

robolectric {
    // The packages scripts/ci/coverage-exclusions.json leaves out of the app's coverage, with their
    // reasons.
    excludedProbePackages.set(
        providers
            .fileContents(
                rootProject.layout.projectDirectory.file("../scripts/ci/coverage-exclusions.json"),
            )
            .asText
            .map { text ->
                val exclusions = JsonSlurper().parseText(text) as Map<*, *>
                (exclusions["app_probe_packages"] as Map<*, *>).keys.map { it as String }
            },
    )
}

val appVersions =
    providers
        .fileContents(rootProject.layout.projectDirectory.file("../version.properties"))
        .asText
        .map { text -> Properties().apply { load(StringReader(text)) } }
val distributionVersion =
    providers.gradleProperty("tntmuxDistributionVersion").map { value ->
        val version =
            requireNotNull(Regex("""([0-9]+):([0-9]+\.[0-9]+\.[0-9]+)""").matchEntire(value)) {
                "Expected a distribution code and name in code:X.Y.Z format"
            }
        val (code, name) = version.destructured
        requireNotNull(code.toIntOrNull()?.takeIf { it > 1000 }) {
            "Invalid distribution version code: $code"
        } to name
    }
val sentryDsn =
    providers
        .gradleProperty("tntmuxSentryDsn")
        .orElse(providers.environmentVariable("TNTMUX_SENTRY_DSN"))
        .orElse("")
        .get()
        .trim()

val sentryDsnMatch =
    Regex(
            """^https://[A-Za-z0-9]+@(?:[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*|\[[0-9A-Fa-f:]+\])(?::(\d{1,5}))?((?:/[A-Za-z0-9._~-]+)*)/\d+$""",
        )
        .matchEntire(sentryDsn)

require(
    sentryDsn.isEmpty() ||
        (sentryDsnMatch != null &&
            sentryDsnMatch.groupValues[1].let { it.isEmpty() || (it.toIntOrNull() in 1..65535) } &&
            sentryDsnMatch.groupValues[2].split('/').none { it == "." || it == ".." }),
) {
    "Invalid tntmuxSentryDsn / TNTMUX_SENTRY_DSN"
}

android {
    namespace = "com.tntmux"
    // Pin the NDK on :app too so AGP strips shipped .so files and extracts
    // native-debug-symbols.zip with the pinned toolchain's llvm-strip/llvm-objcopy.
    ndkVersion = libs.versions.android.ndk.get()

    defaultConfig {
        applicationId = "com.tntmux"
        versionCode = appVersions.get().getProperty("developmentVersionCode").toInt()
        versionName = appVersions.get().getProperty("developmentVersionName")
        resValue("string", "tntmux_sentry_dsn", sentryDsn)

        // Only the ABIs :ffi builds libtntmux_ffi.so
        // for; JNA's AAR ships more (armeabi, mips, …) where the app
        // would install and then crash loading the core.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        resValues = true
    }

    buildTypes {
        // Local development builds share the `.dev` suffix so they install alongside
        // the production `com.tntmux` release.
        getByName("debug") {
            applicationIdSuffix = ".dev"
        }
        // CoveragePlugin calls `coverage.initWith(debug)` before this block runs,
        // so `coverage` sets the suffix explicitly.
        getByName("coverage") {
            applicationIdSuffix = ".dev"
        }
        // Shrunk and optimized by R8, with the rules in proguard-rules.pro.
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                // Archive extracted native debug symbols alongside the release mapping so
                // developers can symbolize native crash tombstones offline (docs/releasing.md).
                debugSymbolLevel = "FULL"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // R8's list of the code it removes, without its optimizer:
            // `scripts/android/run-r8-unused.sh`.
            if (providers.gradleProperty("tntmuxR8Unused").isPresent) proguardFile("r8-unused.pro")
        }
        // Release, signed with this machine's debug key and using `.dev`: the build that
        // `scripts/android/build-apk.py --release` produces and `:app:smoke` drives.
        create("minified") {
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            ndk {
                debugSymbolLevel = "NONE"
            }
            signingConfig = signingConfigs.getByName("debug")
            // The libraries have no minified build type of their own.
            matchingFallbacks += "release"
        }
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    if (distributionVersion.isPresent) {
        for (output in variant.outputs) {
            output.versionCode.set(distributionVersion.map { it.first })
            output.versionName.set(distributionVersion.map { it.second })
        }
    }
}

dependencies {
    implementation(project(":ffi"))
    implementation(project(":core:data"))
    implementation(project(":core:discovery"))
    implementation(project(":core:model"))
    implementation(project(":core:connections"))
    implementation(project(":core:workspace"))
    implementation(project(":core:tmux"))
    implementation(project(":terminal:engine"))
    implementation(project(":diagnostics"))
    implementation(project(":core:ui"))
    implementation(project(":core:secrets"))
    implementation(project(":core:keyvault"))
    implementation(project(":feature:desktop"))
    implementation(project(":feature:hosts"))
    implementation(project(":feature:keys"))
    implementation(project(":feature:sessions"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:hostkeys"))
    implementation(project(":programs"))
    implementation(project(":termlib"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.foundation.layout)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core.compile)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.coroutines.core)
    runtimeOnly(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.core)
    implementation(libs.kotlinx.serialization.json)
    hostJni(project(":termlib"))

    testImplementation(project(":core:input"))
    testImplementation(project(":core:testing"))
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(testFixtures(project(":termlib")))
    testImplementation(testFixtures(project(":terminal:engine")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.activity.compose)
    testImplementation(libs.androidx.annotation)
    testImplementation(libs.androidx.compose.ui.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.core.ktx)
    testImplementation(libs.androidx.lifecycle.runtime)
    testImplementation(libs.guava)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadowapi)
    testImplementation(libs.robolectric.shadows.framework)

    androidTestImplementation(project(":core:input"))
    androidTestImplementation(testFixtures(project(":termlib")))
    androidTestImplementation(testFixtures(project(":terminal:engine")))
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.activity.compose)
    androidTestImplementation(libs.androidx.compose.ui.test)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.datastore.core)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.monitor)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.junit)
    constraints {
        // Espresso 3.7.0 uses the Android 17 InputManager API.
        androidTestRuntimeOnly(libs.androidx.test.espresso)
    }
}

// The dev coverage tools use the same locked JaCoCo version as the report.
val coverageTools =
    configurations.create("coverageTools") {
        isCanBeConsumed = false
    }

dependencies {
    coverageTools(libs.jacoco.core)
}

tasks.register<CheckCoverageIsolation>("checkCoverageIsolation") {
    val classpaths =
        listOf("debugRuntimeClasspath", "releaseRuntimeClasspath", "minifiedRuntimeClasspath")
    classpaths.forEach { name ->
        val root = configurations.named(name).flatMap { it.incoming.resolutionResult.rootComponent }
        leakedProjects.put(name, root.map(CheckCoverageIsolation::leakedProjects))
        leakedModules.put(name, root.map(CheckCoverageIsolation::leakedModules))
    }
}

tasks.register("coverageHost") {
    dependsOn(":coverageHost")
}

tasks.register("resolveCoverageDependencies") {
    doLast {
        // Resolve without executing any downloaded coverage code: for reviewed
        // pin/lock/checksum updates, and once for scripts/dev's JaCoCo tools on
        // a fresh Gradle home. Not ordinary CI.
        configurations
            .filter {
                it.isCanBeResolved &&
                    (it.name.contains("coverage", true) || it.name.contains("jacoco", true))
            }
            .forEach {
                it.incoming.resolutionResult.allDependencies
                if (it.name == "coverageTools" || it.name.startsWith("jacoco")) it.resolve()
            }
    }
}

tasks.register("resolveHostTestDependencies") {
    doLast {
        // Pin-update operation only: download/verify artifacts, never run tests.
        configurations
            .filter {
                it.isCanBeResolved &&
                    ((it.name.contains("UnitTest") && it.name.endsWith("Classpath")) ||
                        it.name == "robolectricSdk" ||
                        it.name == "coverageRuntimeClasspath")
            }
            .forEach {
                it.incoming
                    .artifactView {
                        componentFilter { id ->
                            id is org.gradle.api.artifacts.component.ModuleComponentIdentifier
                        }
                    }
                    .files
                    .files
            }
    }
}
