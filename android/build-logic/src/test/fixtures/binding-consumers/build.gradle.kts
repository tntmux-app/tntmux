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
    alias(libs.plugins.android.library) apply false
    id("tntmux.android-library") apply false
}

dependencyLocking { lockAllConfigurations() }

tasks.register("verifyBindingConsumers") {
    dependsOn(
        listOf(":androidMain", ":androidUnit", ":androidDevice", ":androidFixtures").map {
            "$it:checkBindingConsumers"
        },
    )
}
