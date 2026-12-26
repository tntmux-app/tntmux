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
    // Seeded runs can cover 20,000 seeds (or run single-threaded under JaCoCo via
    // scripts/dev/test.py), so raise the 12-minute default task timeout to 25 minutes inside
    // acceptance.yml's 30-minute step timeout.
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
