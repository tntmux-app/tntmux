plugins {
    id("tntmux.android-library")
    id("tntmux.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.tntmux.core.testing"
    testFixtures.enable = true
    // Match coverage consumers and run dependency analysis without instrumenting fixtures.
    buildTypes.create("coverage") {
        initWith(buildTypes.getByName("debug"))
        matchingFallbacks.add("debug")
    }
}

androidComponents.beforeVariants { variant ->
    // This library provides fixtures to other modules' test suites.
    variant.deviceTests.values.forEach { it.enable = false }
    variant.hostTests.values.forEach { it.enable = false }
}

dependencies {
    api(project(":core:input"))
    testFixturesApi(libs.androidx.activity)
    testFixturesApi(libs.androidx.compose.ui)
    testFixturesApi(libs.androidx.compose.ui.test)
    testFixturesApi(project(":core:model"))
    testFixturesImplementation(libs.androidx.compose.foundation)
    testFixturesImplementation(libs.androidx.compose.foundation.layout)
    testFixturesImplementation(libs.androidx.compose.ui.graphics)
    testFixturesImplementation(libs.androidx.compose.ui.unit)
    testFixturesCompileOnly(project(":core:connections"))
    testFixturesCompileOnly(project(":core:data"))
    testFixturesApi(project(":core:ui"))
    testFixturesCompileOnly(project(":core:workspace"))
    testFixturesCompileOnly(project(":terminal:engine"))
    testFixturesCompileOnly(project(":termlib"))
    testFixturesCompileOnly(project(":ffi"))
    testFixturesCompileOnly(project(":programs"))
    testFixturesApi(platform(libs.androidx.compose.bom))
    testFixturesImplementation(libs.androidx.activity.compose)
    testFixturesImplementation(libs.androidx.compose.material3)
    testFixturesImplementation(libs.androidx.compose.ui.test.junit4)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesCompileOnly(libs.junit)
    testFixturesCompileOnly(libs.robolectric)
    constraints {
        // Align these AndroidX dependencies across the fixture and its test consumers.
        testFixturesApi(libs.androidx.lifecycle.common)
        testFixturesApi(libs.androidx.lifecycle.runtime)
        testFixturesApi(libs.androidx.lifecycle.runtime.compose)
        testFixturesApi(libs.androidx.lifecycle.viewmodel)
        testFixturesApi(libs.androidx.lifecycle.viewmodel.savedstate)
        testFixturesApi(libs.androidx.navigationevent)
        testFixturesApi(libs.androidx.navigationevent.compose)
        testFixturesApi(libs.androidx.test.espresso)
        testFixturesApi(libs.androidx.test.junit)
    }
    compileOnly(project(":core:connections"))
    compileOnly(project(":core:data"))
    compileOnly(project(":diagnostics"))
    compileOnly(project(":core:workspace"))
    compileOnly(project(":terminal:engine"))
    // The Compose compiler is enabled for the entire test-support module.
    compileOnly(platform(libs.androidx.compose.bom))
    compileOnly(libs.androidx.compose.runtime)
    compileOnly(libs.androidx.datastore.core)
    compileOnly(libs.kotlinx.coroutines.test)
    // Fixtures that use FFI records are called by tests that already depend on :ffi.
    compileOnly(project(":ffi"))
    api(project(":core:model"))
    compileOnly(project(":programs"))
    compileOnly(project(":termlib"))
}
