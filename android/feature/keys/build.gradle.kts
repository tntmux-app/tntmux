plugins {
    id("tntmux.feature")
    id("tntmux.robolectric")
}

android { namespace = "com.tntmux.feature.keys" }

dependencies {
    api(libs.androidx.compose.foundation.layout)
    api(libs.androidx.compose.runtime)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    testImplementation(libs.androidx.compose.ui.test)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(project(":core:secrets"))
    testImplementation(testFixtures(project(":core:keyvault")))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    api(project(":core:keyvault"))
    implementation(project(":core:model"))
    api(project(":core:ui"))
    api(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.activity.compose)
    api(libs.androidx.lifecycle.viewmodel)
    api(libs.kotlinx.coroutines.core)
}
