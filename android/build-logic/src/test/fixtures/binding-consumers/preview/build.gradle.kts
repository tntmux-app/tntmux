import com.tntmux.buildlogic.BindingConsumersPlugin

plugins { `java-library` }

apply<BindingConsumersPlugin>()

dependencyLocking { lockAllConfigurations() }

java {
    val target = JavaVersion.toVersion(libs.versions.java.target.get())
    sourceCompatibility = target
    targetCompatibility = target
}

val previewClasspath =
    configurations.register("previewCompileClasspath") {
        isCanBeConsumed = false
        isCanBeResolved = true
        attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
        dependencies.add(project.dependencies.project(mapOf("path" to ":ffi")))
    }

tasks.register<JavaCompile>("compilePreviewJava") {
    source(fileTree("src/preview/java"))
    classpath = files(previewClasspath)
    destinationDirectory = layout.buildDirectory.dir("classes/preview")
    options.release = libs.versions.java.target.get().toInt()
}
