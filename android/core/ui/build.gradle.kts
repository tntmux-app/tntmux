plugins {
    id("tntmux.android-library")
    id("tntmux.robolectric")
    id("tntmux.coverage")
    id("tntmux.compose")
}

android { namespace = "com.tntmux.core.ui" }

dependencies {
    api(libs.androidx.compose.foundation.layout)
    api(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    api(project(":core:input"))
    api(project(":core:connections"))
    implementation(project(":core:model"))
    api(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.material3)
    api(libs.androidx.compose.ui)
    implementation(libs.kotlinx.coroutines.core)
    constraints {
        // Keep Material 3's transitive activity-compose aligned with the pinned version.
        implementation(libs.androidx.activity.compose)
    }
}
