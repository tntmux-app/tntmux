plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android { namespace = "com.tntmux.core.connections" }

dependencies {
    testImplementation(project(":core:data"))
    testImplementation(libs.junit)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime.annotation)
    implementation(project(":ffi"))
    api(project(":core:model"))
}
