pluginManagement { repositories { mavenCentral() } }

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
    versionCatalogs { create("libs") { from(files("android/gradle/libs.versions.toml")) } }
}

rootProject.name = "tntmux-formatting"
