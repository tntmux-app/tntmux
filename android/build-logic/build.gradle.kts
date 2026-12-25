plugins {
    `java-gradle-plugin`
}

dependencyLocking {
    lockAllConfigurations()
}

tasks.withType<JavaCompile>().configureEach {
    options.release = libs.versions.java.target.get().toInt()
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

dependencies {
    // AGP's public API; the Android plugin the projects apply provides it at run time.
    compileOnly(libs.gradle.agp.api)
    compileOnly(libs.gradle.kotlin.api)
    testImplementation(libs.junit)
}

gradlePlugin {
    plugins {
        register("androidApplication") {
            id = "tntmux.android-application"
            implementationClass = "com.tntmux.buildlogic.AndroidApplicationPlugin"
        }
        register("androidTest") {
            id = "tntmux.android-test"
            implementationClass = "com.tntmux.buildlogic.AndroidTestPlugin"
        }
        register("androidLibrary") {
            id = "tntmux.android-library"
            implementationClass = "com.tntmux.buildlogic.AndroidLibraryPlugin"
        }
        register("compose") {
            id = "tntmux.compose"
            implementationClass = "com.tntmux.buildlogic.ComposePlugin"
        }
        register("coverage") {
            id = "tntmux.coverage"
            implementationClass = "com.tntmux.buildlogic.CoveragePlugin"
        }
        register("feature") {
            id = "tntmux.feature"
            implementationClass = "com.tntmux.buildlogic.FeaturePlugin"
        }
        register("jvmLibrary") {
            id = "tntmux.jvm-library"
            implementationClass = "com.tntmux.buildlogic.JvmLibraryPlugin"
        }
        register("robolectric") {
            id = "tntmux.robolectric"
            implementationClass = "com.tntmux.buildlogic.RobolectricPlugin"
        }
        register("termlibHost") {
            id = "tntmux.termlib-host"
            implementationClass = "com.tntmux.buildlogic.TermlibHostPlugin"
        }
        register("moduleLayers") {
            id = "tntmux.module-layers"
            implementationClass = "com.tntmux.buildlogic.ModuleLayersPlugin"
        }
        register("hostTests") {
            id = "tntmux.host-tests"
            implementationClass = "com.tntmux.buildlogic.HostTestsPlugin"
        }
        register("rustLibrary") {
            id = "tntmux.rust-library"
            implementationClass = "com.tntmux.buildlogic.RustLibraryPlugin"
        }
    }
}
