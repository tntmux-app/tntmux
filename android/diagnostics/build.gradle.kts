plugins {
    id("tntmux.android-library")
    id("tntmux.robolectric")
    id("tntmux.coverage")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android { namespace = "com.tntmux.diagnostics" }

dependencies {
    api(libs.kotlinx.serialization.core)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadowapi)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    implementation(project(":ffi"))
    api(project(":core:model"))
    api(project(":core:workspace"))
    api(project(":termlib"))
    implementation(libs.kotlinx.serialization.json)
}
