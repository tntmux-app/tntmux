plugins {
    id("tntmux.feature")
    id("tntmux.robolectric")
}

android { namespace = "com.tntmux.feature.settings" }

dependencies {
    api(libs.androidx.compose.foundation.layout)
    api(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.text)
    implementation(libs.androidx.compose.ui.unit)
    testImplementation(libs.androidx.activity)
    testImplementation(libs.androidx.compose.ui.test)
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(project(":core:testing"))
    testImplementation(testFixtures(project(":core:testing")))
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.activity.compose)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Kotlin reads CollectionFakeRepository's supertype. Workspace supplies it at runtime.
    testCompileOnly(project(":core:data"))
    implementation(project(":core:input"))
    api(project(":core:model"))
    implementation(project(":core:ui"))
    api(project(":core:workspace"))
    api(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.kotlinx.coroutines.core)
}
