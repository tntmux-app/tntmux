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
    // The Gradle plugins share one Kotlin runtime. The analyzer reads bytecode in its own worker.
    configurations.classpath {
        resolutionStrategy {
            activateDependencyLocking()
            eachDependency {
                if (
                    requested.group == "org.jetbrains.kotlin" &&
                        requested.name in
                            setOf(
                                "kotlin-bom",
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
    jacoco
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.dependency.analysis)
    id("tntmux.coverage") apply false
    id("tntmux.module-layers")
}

dependencyLocking {
    lockAllConfigurations()
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

apply(from = "gradle/dependency-analysis-policy.gradle")

dependencyAnalysis {
    reporting { printBuildHealth(true) }
}

@Suppress("UNCHECKED_CAST")
val moduleConventions = extra["moduleConventions"] as Map<String, Set<String>>
val androidCoverageConventions =
    setOf("tntmux.android-application", "tntmux.feature", "tntmux.coverage")
val androidCoverageModules =
    moduleConventions
        .filterValues { ids ->
            "tntmux.jvm-library" !in ids && ids.any(androidCoverageConventions::contains)
        }
        .keys
val jvmCoverageModules = moduleConventions.filterValues { "tntmux.jvm-library" in it }.keys
val coverageModules = androidCoverageModules + jvmCoverageModules

val analyzedProjectPaths = coverageModules + ":core:testing"

extra["analyzedProjectPaths"] = analyzedProjectPaths

apply(from = "gradle/compile-only-dependencies.gradle")

val dependencyAnalysisReport =
    tasks.named<GenerateBuildHealthTask>("generateBuildHealth").flatMap { it.output }
val verifyDependencyAnalysisScope =
    tasks.register("verifyDependencyAnalysisScope") {
        val expected = analyzedProjectPaths
        val reportFile = dependencyAnalysisReport
        inputs.file(reportFile).withPathSensitivity(PathSensitivity.NONE)
        inputs.property("expectedProjects", expected.sorted())
        doLast {
            val report = JsonSlurper().parse(reportFile.get().asFile) as Map<*, *>
            val projects =
                (report["projectAdvice"] as List<*>).map {
                    (it as Map<*, *>)["projectPath"] as String
                }
            val actual = projects.toSet()
            check(
                report["projectCount"] == expected.size &&
                    projects.size == expected.size &&
                    actual == expected,
            ) {
                "Dependency analysis must report on the coverage and test support modules. Expected %d, got %s. Missing %s. Unexpected %s."
                    .format(
                        expected.size,
                        report["projectCount"],
                        expected - actual,
                        actual - expected,
                    )
            }
        }
    }

tasks.named("buildHealth") { dependsOn(verifyDependencyAnalysisScope) }

val hostCoverageClassInputs = configurations.dependencyScope("hostCoverageClassInputs")
val hostCoverageProbeInputs = configurations.dependencyScope("hostCoverageProbeInputs")
val hostCoverageClasses =
    configurations.resolvable("hostCoverageClasses") {
        extendsFrom(hostCoverageClassInputs.get())
        isTransitive = false
    }
val hostCoverageProbes =
    configurations.resolvable("hostCoverageProbes") {
        extendsFrom(hostCoverageProbeInputs.get())
        isTransitive = false
    }

dependencies {
    for (path in coverageModules) {
        add(
            hostCoverageClassInputs.name,
            project(path = path, configuration = "hostCoverageClasses"),
        )
        add(
            hostCoverageProbeInputs.name,
            project(path = path, configuration = "hostCoverageProbes"),
        )
    }
}

// Report on the original bytecode and combined execution data. Several test JVMs can
// exercise different probes of the same class, which merging their XML would miss.
tasks.register<JacocoReport>("coverageHost") {
    classDirectories.from(hostCoverageClasses)
    executionData.from(hostCoverageProbes)
    doFirst {
        val missing = executionData.files.filter { !it.isFile || it.length() == 0L }
        check(missing.isEmpty()) { "Missing host coverage data: " + missing.joinToString() }
    }
    reports {
        xml.required = true
        xml.outputLocation = layout.buildDirectory.file("reports/coverage/host.xml")
        html.required = false
        csv.required = false
    }
}

tasks.register("testHostDebug") {
    dependsOn(coverageModules.map { "$it:checkHostDebug" })
}

tasks.register("lintHost") {
    dependsOn(tasks.named("buildHealth"))
    dependsOn(androidCoverageModules.map { "$it:lintCoverage" })
}

tasks.register("checkAllBindingConsumers") {
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
    dependsOn(moduleConventions.keys.filter { it != ":ffi" }.map { "$it:checkBindingConsumers" })
}
