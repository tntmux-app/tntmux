plugins {
    id("tntmux.jvm-library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(libs.kotlinx.serialization.core)
    api(project(":core:input"))
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}
