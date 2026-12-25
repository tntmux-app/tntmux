plugins {
    alias(libs.plugins.android.library)
    id("tntmux.android-library")
}

android {
    namespace = "com.tntmux.buildlogic.fixture.androiddevice"
}

androidComponents.beforeVariants { variant -> variant.enable = variant.buildType == "debug" }

dependencies {
    androidTestImplementation(project(":ffi"))
}
