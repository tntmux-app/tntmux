plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android { namespace = "com.tntmux.core.data" }

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.core)
    testImplementation(project(":core:testing"))
    testImplementation(libs.kotlinx.coroutines.test)
    api(project(":core:model"))
    api(libs.androidx.datastore.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}
