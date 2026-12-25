import com.tntmux.buildlogic.BindingConsumersPlugin

plugins { `java-library` }

apply<BindingConsumersPlugin>()

dependencyLocking { lockAllConfigurations() }

java {
    val target = JavaVersion.toVersion(libs.versions.java.target.get())
    sourceCompatibility = target
    targetCompatibility = target
}

val bindings = configurations.create("bindings")

configurations.api { extendsFrom(bindings) }

dependencies { add(bindings.name, project(":ffi")) }
