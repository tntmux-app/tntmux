plugins {
    alias(libs.plugins.android.library)
    id("tntmux.android-library")
}

android {
    namespace = "com.tntmux.buildlogic.fixture.androidunit"
}

androidComponents.beforeVariants { variant -> variant.enable = variant.buildType == "debug" }

dependencies {
    testImplementation(project(":ffi"))
}
