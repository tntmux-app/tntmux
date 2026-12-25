plugins {
    alias(libs.plugins.android.library)
    id("tntmux.android-library")
}

android {
    namespace = "com.tntmux.buildlogic.fixture.androidfixtures"
    testFixtures.enable = true
}

androidComponents.beforeVariants { variant -> variant.enable = variant.buildType == "debug" }

dependencies {
    testFixturesImplementation(project(":ffi"))
}
