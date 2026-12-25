plugins {
    `java-library`
    id("com.autonomousapps.dependency-analysis")
}

dependencyLocking {
    lockAllConfigurations()
}

java {
    val target = JavaVersion.toVersion(libs.versions.java.target.get())
    sourceCompatibility = target
    targetCompatibility = target
}

dependencies {
    compileOnlyApi(libs.junit)
    compileOnlyApi(libs.androidx.annotation) {
        isTransitive = false
    }
}
