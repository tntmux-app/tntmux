import com.diffplug.spotless.Provisioner
import com.diffplug.spotless.kotlin.KtfmtStep
import org.gradle.api.attributes.java.TargetJvmEnvironment

buildscript { configurations.classpath { resolutionStrategy.activateDependencyLocking() } }

plugins { alias(libs.plugins.spotless) }

dependencyLocking { lockAllConfigurations() }

val formatterEngine =
    configurations.resolvable("formatterEngine") {
        attributes {
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(
                TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE,
                objects.named(TargetJvmEnvironment.STANDARD_JVM),
            )
        }
    }

dependencies { add("formatterEngine", libs.ktfmt) }

val formatterVersion = libs.versions.ktfmt.get()
val formatterModule = libs.ktfmt.get().module
// Spotless normally resolves ktfmt in a detached configuration. Load the locked classpath.
val formatterProvisioner = Provisioner { transitive, coordinates ->
    require(transitive && coordinates.toSet() == setOf("$formatterModule:$formatterVersion"))
    formatterEngine.get().files
}

val kotlinFormat = layout.projectDirectory.file("scripts/ci/kotlin_format.py")
val kotlinSources =
    providers
        .exec { commandLine("python3", kotlinFormat.asFile, "--list-files") }
        .standardOutput
        .asText
        .map { it.split('\u0000').filter(String::isNotEmpty) }
val checkKotlinImports =
    tasks.register<Exec>("checkKotlinImports") {
        commandLine("python3", kotlinFormat.asFile, "--check-imports")
    }

spotless {
    kotlin {
        target(files(kotlinSources))
        val options =
            KtfmtStep.KtfmtFormattingOptions().apply {
                setBlockIndent(4)
                setContinuationIndent(4)
                setMaxWidth(100)
                setRemoveUnusedImports(true)
            }
        addStep(
            KtfmtStep.create(
                formatterVersion,
                formatterProvisioner,
                KtfmtStep.Style.GOOGLE,
                options,
            ),
        )
    }
}

tasks.named("spotlessKotlin") { inputs.files(formatterEngine) }

tasks.named("spotlessKotlinCheck") { dependsOn(checkKotlinImports) }
