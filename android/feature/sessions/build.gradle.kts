plugins {
    id("tntmux.feature")
    id("tntmux.robolectric")
}

android { namespace = "com.tntmux.feature.sessions" }

dependencies {
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.foundation.layout)
    api(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    testImplementation(libs.androidx.compose.ui.test)
    testImplementation(libs.robolectric.annotations)
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":ffi"))
    api(project(":core:connections"))
    api(project(":core:model"))
    api(project(":core:ui"))
    api(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    api(libs.kotlinx.coroutines.core)
    api(libs.androidx.lifecycle.viewmodel)
}
