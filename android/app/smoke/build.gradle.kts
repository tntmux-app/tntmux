// The black-box smoke: a test APK of its own that drives the app's minified build from outside,
// as a person would, so it shows what R8 removed or changed that the app needs.
plugins {
    id("tntmux.android-test")
}

android {
    namespace = "com.tntmux.app.smoke"
    targetProjectPath = ":app"

    buildTypes {
        create("minified") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // The test runs in its own process, beside the app's, and reaches the app only through the
    // screen.
    @Suppress("UnstableApiUsage")
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

androidComponents {
    beforeVariants { variant -> variant.enable = variant.buildType == "minified" }
}

dependencies {
    implementation(libs.androidx.test.runner)
    implementation(libs.androidx.test.junit)
    implementation(libs.junit)
    constraints {
        // androidx.test asks for an older lifecycle than the app ships: take the app's.
        implementation(libs.androidx.lifecycle.common)
    }
}
