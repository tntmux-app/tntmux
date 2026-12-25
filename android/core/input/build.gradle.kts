plugins {
    id("tntmux.jvm-library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

dependencies {
    api(libs.kotlinx.serialization.core)
    testImplementation(libs.junit)
}
