import java.time.Duration

plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android { namespace = "com.tntmux.terminal.input" }

val keyboardSeed = providers.gradleProperty("tntmuxKeyboardSeed")
val keyboardSeedCount = providers.gradleProperty("tntmuxKeyboardSeedCount")

tasks.withType<Test>().configureEach {
    val seed = keyboardSeed.orNull
    val count = keyboardSeedCount.orNull
    seed?.let { systemProperty("tntmux.keyboardSeed", it) }
    count?.let { systemProperty("tntmux.keyboardSeedCount", it) }
    // The nightly 20,000-seed adversarial pass runs under JaCoCo and can exceed the 12-minute
    // default task timeout on hosted 4-vCPU runners; acceptance.yml gives the step 30 minutes.
    if (!seed.isNullOrBlank() || !count.isNullOrBlank()) timeout.set(Duration.ofMinutes(25))
}

dependencies {
    testImplementation(project(":programs"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    api(project(":core:input"))
    api(project(":termlib"))
}
