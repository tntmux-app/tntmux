pluginManagement {
    includeBuild("build-logic")
    // AGP 9 supplies Kotlin for Android modules and rejects `org.jetbrains.kotlin.android`.
    resolutionStrategy.eachPlugin {
        if (requested.id.id == "org.jetbrains.kotlin.jvm" && requested.version != null) {
            useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
        }
    }
    repositories {
        google()
        mavenCentral()
    }
}

apply(from = "gradle/wrapper/check-distribution.gradle")

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "tntmux-android"

include(":app", ":app:smoke")

include(":ffi")

include(":termlib")

include(":core:input", ":core:model", ":core:data", ":core:discovery", ":core:testing")

include(":programs")

include(
    ":core:connections",
    ":core:workspace",
    ":core:tmux",
    ":terminal:input",
    ":terminal:engine",
    ":diagnostics",
)

include(
    ":core:ui",
    ":core:secrets",
    ":core:keyvault",
    ":feature:desktop",
    ":feature:hosts",
    ":feature:keys",
    ":feature:sessions",
    ":feature:settings",
    ":feature:hostkeys",
)

fun ProjectDescriptor.descendants(): List<ProjectDescriptor> = children.flatMap {
    listOf(it) + it.descendants()
}

// Read the literal convention declarations before any project configures. The
// file providers make changes to module scripts invalidate the configuration cache.
val commentsAndStrings = Regex("""(?s)/\*.*?\*/|//[^\r\n]*|"(?:\\.|[^"\\])*"""")
val pluginsBlock = Regex("""(?m)^\s*plugins\s*\{([^}]*)}""")
val appliedConvention =
    Regex(
        """\bid\s*\(\s*"(tntmux\.[\w-]+)"\s*\)(?!\s*\.?\s*apply\s*(?:false\b|\(\s*false\s*\)))""",
    )
val conventions =
    rootProject
        .descendants()
        .mapNotNull { module ->
            val directory = module.path.removePrefix(":").replace(':', '/')
            val buildFile = layout.settingsDirectory.file("$directory/build.gradle.kts")
            val source = providers.fileContents(buildFile).asText.orNull ?: return@mapNotNull null
            val script =
                commentsAndStrings.replace(source) { token ->
                    if (token.value.startsWith("/")) " " else token.value
                }
            val block = pluginsBlock.find(script)?.groupValues?.get(1).orEmpty()
            module.path to appliedConvention.findAll(block).map { it.groupValues[1] }.toSet()
        }
        .toMap()

fun installModuleConventions(inventory: Map<String, Set<String>>) {
    gradle.lifecycle.beforeProject {
        if (path == ":") {
            extensions.extraProperties.set("moduleConventions", inventory)
        }
    }
}

installModuleConventions(conventions)
