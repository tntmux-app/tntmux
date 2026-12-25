import org.gradle.process.CommandLineArgumentProvider

plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
    id("tntmux.robolectric")
    id("tntmux.host-tests")
}

android {
    namespace = "com.tntmux.programs"
    testOptions.unitTests.isIncludeAndroidResources = false
}

robolectric {
    instrumentSandboxClasses.set(false)
}

abstract class ProgramRecordingArgs : CommandLineArgumentProvider {
    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val recordings: DirectoryProperty

    override fun asArguments() =
        recordings.orNull?.let { listOf("-Dtntmux.programRecordings=${it.asFile}") }.orEmpty()
}

val recordingsDirectory =
    providers.gradleProperty("tntmuxProgramRecordings").map {
        File(it).also { file ->
            require(file.isAbsolute) { "Use an absolute path for tntmuxProgramRecordings" }
        }
    }

tasks.withType<Test>().configureEach {
    val args = objects.newInstance<ProgramRecordingArgs>()
    args.recordings.fileProvider(recordingsDirectory)
    jvmArgumentProviders.add(args)
}

dependencies {
    testImplementation(libs.robolectric.annotations)
    testImplementation(libs.robolectric.shadows.framework)
    testImplementation(project(":core:testing"))
    testImplementation(project(":core:input"))
    testImplementation(testFixtures(project(":termlib")))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.serialization.json)
    hostJni(project(":termlib"))
    api(project(":termlib"))
    api(libs.kotlinx.coroutines.core)
}
