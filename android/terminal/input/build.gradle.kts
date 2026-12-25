plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android { namespace = "com.tntmux.terminal.input" }

val keyboardSeed = providers.gradleProperty("tntmuxKeyboardSeed")
val keyboardSeedCount = providers.gradleProperty("tntmuxKeyboardSeedCount")

tasks.withType<Test>().configureEach {
    keyboardSeed.orNull?.let { systemProperty("tntmux.keyboardSeed", it) }
    keyboardSeedCount.orNull?.let { systemProperty("tntmux.keyboardSeedCount", it) }
}

dependencies {
    testImplementation(project(":programs"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    api(project(":core:input"))
    api(project(":termlib"))
}
