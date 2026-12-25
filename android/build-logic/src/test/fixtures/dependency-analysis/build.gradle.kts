import com.autonomousapps.tasks.GenerateBuildHealthTask
import groovy.json.JsonSlurper

buildscript {
    val kotlinVersion =
        project.extensions
            .getByType<VersionCatalogsExtension>()
            .named("libs")
            .findVersion("kotlin")
            .orElseThrow()
            .requiredVersion
    configurations.classpath {
        resolutionStrategy {
            activateDependencyLocking()
            eachDependency {
                if (
                    requested.group == "org.jetbrains.kotlin" &&
                        requested.name in
                            setOf(
                                "kotlin-bom",
                                "kotlin-gradle-plugin",
                                "kotlin-reflect",
                                "kotlin-stdlib",
                                "kotlin-stdlib-jdk7",
                                "kotlin-stdlib-jdk8",
                            )
                ) {
                    useVersion(kotlinVersion)
                }
            }
        }
    }
}

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.dependency.analysis)
}

dependencyLocking {
    lockAllConfigurations()
}

android {
    namespace = "com.tntmux.buildlogic.canary"
    compileSdk = libs.versions.android.compile.sdk.asProvider().get().toInt()
    compileSdkMinor = libs.versions.android.compile.sdk.minor.get().toInt()
    buildToolsVersion = libs.versions.android.build.tools.get()
    defaultConfig {
        minSdk = libs.versions.android.min.sdk.get().toInt()
    }
    compileOptions {
        val target = JavaVersion.toVersion(libs.versions.java.target.get())
        sourceCompatibility = target
        targetCompatibility = target
    }
    buildTypes.create("coverage")
    testFixtures.enable = true
}

androidComponents.beforeVariants { variant ->
    variant.enable = variant.buildType == "coverage"
    variant.deviceTests.values.forEach { it.enable = false }
    variant.hostTests.values.forEach { it.enable = false }
}

dependencies {
    // Main uses JUnit; the test fixture uses coroutines. Each is unused in the other scope.
    implementation(libs.androidx.annotation)
    compileOnly(libs.junit)
    compileOnly(libs.kotlinx.coroutines.test)
    add("coverageCompileOnly", libs.kotlinx.coroutines.test)
    testFixturesCompileOnly(libs.junit)
    testFixturesCompileOnly(libs.kotlinx.coroutines.test)
}

apply(from = "../../../../../gradle/dependency-analysis-policy.gradle")

extra["analyzedProjectPaths"] = listOf(":", ":jvm")

apply(from = "../../../../../gradle/compile-only-dependencies.gradle")

val reportTask = tasks.named<GenerateBuildHealthTask>("generateBuildHealth")

tasks.register("verifyUnusedDependency") {
    val report = reportTask.flatMap { it.output }
    val shouldFail = reportTask.flatMap { it.outputFail }
    val unusedModule = libs.androidx.annotation.get().module
    val unusedCoordinate = "${unusedModule.group}:${unusedModule.name}"
    dependsOn(reportTask)
    inputs.files(report, shouldFail).withPathSensitivity(PathSensitivity.NONE)
    inputs.property("unusedCoordinate", unusedCoordinate)
    doLast {
        val health = JsonSlurper().parse(report.get().asFile) as Map<*, *>
        val projects = (health["projectAdvice"] as List<*>).filterIsInstance<Map<*, *>>()
        val advice = projects.single { it["projectPath"] == ":" }
        val findings = (advice["dependencyAdvice"] as List<*>).filterIsInstance<Map<*, *>>()
        check(
            findings.any { finding ->
                val coordinate = finding["coordinates"] as Map<*, *>
                coordinate["identifier"] == unusedCoordinate &&
                    finding["fromConfiguration"] == "implementation" &&
                    finding["toConfiguration"] == null
            },
        ) {
            "Dependency analysis did not report the unused ${unusedCoordinate} declaration"
        }
        // The plugin's buildHealth task uses this file to decide whether to fail.
        check(shouldFail.get().asFile.readText() == "true") {
            "Dependency analysis did not mark its unused-dependency result as fatal"
        }
    }
}
