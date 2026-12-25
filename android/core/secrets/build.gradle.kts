plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.tntmux.core.secrets"
    defaultConfig.testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    testOptions.targetSdk = libs.versions.android.target.sdk.get().toInt()
}

dependencies {
    androidTestImplementation(libs.junit)
    api(libs.kotlinx.serialization.core)
    implementation(project(":core:model"))
    androidTestImplementation(libs.androidx.test.junit)
    androidTestRuntimeOnly(libs.androidx.test.runner)
    constraints {
        // AndroidX Test's lifecycle interfaces share the key vault suite's pin.
        androidTestImplementation(libs.androidx.lifecycle.common)
    }
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":core:connections"))
    implementation(project(":core:data"))
    api(libs.kotlinx.coroutines.core)
    api(libs.androidx.datastore.core)
    implementation(libs.kotlinx.serialization.json)
}
