plugins {
    alias(libs.plugins.android.library)
    id("tntmux.android-library")
}

android {
    namespace = "com.tntmux.buildlogic.fixture.androidapi"
}

androidComponents.beforeVariants { variant -> variant.enable = variant.buildType == "debug" }

val bindings = configurations.dependencyScope("bindings")

configurations.named("api") { extendsFrom(bindings.get()) }

dependencies { add(bindings.name, project(":ffi")) }
