plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
    id("tntmux.robolectric")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.tntmux.core.keyvault"
    testFixtures.enable = true
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    }
    testOptions.targetSdk = libs.versions.android.target.sdk.get().toInt()
}

dependencies {
    androidTestImplementation(libs.androidx.test.monitor)
    androidTestImplementation(libs.junit)
    api(libs.kotlinx.serialization.core)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadowapi)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(libs.junit)
    implementation(project(":ffi"))
    implementation(project(":core:connections"))
    implementation(project(":core:data"))
    api(project(":core:secrets"))
    api(libs.kotlinx.coroutines.core)
    api(libs.androidx.datastore.core)
    implementation(libs.kotlinx.serialization.json)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestRuntimeOnly(libs.androidx.test.runner)
    // Fixture consumers supply these modules on their test runtime classpaths.
    testFixturesCompileOnly(project(":core:secrets"))
    testFixturesCompileOnly(project(":ffi"))
    testFixturesImplementation(libs.androidx.datastore.core)
    testFixturesImplementation(libs.junit)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
}
