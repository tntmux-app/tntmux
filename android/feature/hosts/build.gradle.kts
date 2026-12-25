plugins {
    id("tntmux.feature")
    id("tntmux.robolectric")
}

android { namespace = "com.tntmux.feature.hosts" }

dependencies {
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.foundation.layout)
    api(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui.geometry)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    testImplementation(libs.androidx.activity)
    testImplementation(libs.androidx.compose.ui.test)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":core:connections"))
    api(project(":core:model"))
    api(project(":core:data"))
    api(project(":core:discovery"))
    api(project(":core:keyvault"))
    api(project(":core:secrets"))
    api(project(":core:ui"))
    api(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    api(libs.kotlinx.coroutines.core)
    api(libs.androidx.lifecycle.viewmodel)
}
