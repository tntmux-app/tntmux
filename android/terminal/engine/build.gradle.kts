plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android {
    namespace = "com.tntmux.terminal.engine"
    // The engine's screen text, which the app's tests read.
    testFixtures.enable = true
}

dependencies {
    implementation(project(":ffi"))
    api(project(":core:input"))
    api(project(":core:workspace"))
    implementation(project(":terminal:input"))
    implementation(project(":termlib"))
    implementation(libs.kotlinx.coroutines.core)
    testFixturesApi(project(":core:workspace"))
    testFixturesImplementation(project(":termlib"))
    testFixturesImplementation(testFixtures(project(":termlib")))
    testFixturesImplementation(libs.kotlinx.coroutines.core)
}
