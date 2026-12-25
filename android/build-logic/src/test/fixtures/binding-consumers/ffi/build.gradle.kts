plugins { `java-library` }

dependencyLocking { lockAllConfigurations() }

java {
    val target = JavaVersion.toVersion(libs.versions.java.target.get())
    sourceCompatibility = target
    targetCompatibility = target
}
