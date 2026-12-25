plugins {
    id("tntmux.host-tests")
    id("tntmux.android-library")
    id("tntmux.coverage")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android { namespace = "com.tntmux.core.workspace" }

dependencies {
    implementation(libs.kotlinx.serialization.core)
    hostJni(project(":termlib"))
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // The shared termlib controller fixture constructs the engine at runtime.
    testRuntimeOnly(project(":terminal:engine"))
    implementation(project(":ffi"))
    api(project(":core:connections"))
    api(project(":core:data"))
    api(project(":core:input"))
    api(project(":core:model"))
    api(project(":programs"))
    api(project(":termlib"))
    implementation(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
}
