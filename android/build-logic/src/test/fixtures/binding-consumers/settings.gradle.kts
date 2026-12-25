pluginManagement {
    includeBuild("../../../..")
    repositories {
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") { from(files("../../../../../gradle/libs.versions.toml")) }
    }
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "binding-consumers-fixture"

include(
    ":ffi",
    ":androidMain",
    ":androidUnit",
    ":androidDevice",
    ":androidFixtures",
    ":preview",
    ":api",
    ":androidApi",
)
