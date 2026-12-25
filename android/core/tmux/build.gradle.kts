plugins {
    id("tntmux.android-library")
    id("tntmux.coverage")
}

android { namespace = "com.tntmux.core.tmux" }

dependencies {
    testImplementation(project(":core:testing"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    api(project(":core:keyvault"))
    api(project(":core:secrets"))
    implementation(project(":ffi"))
    api(project(":core:connections"))
    api(project(":core:model"))
    api(project(":core:workspace"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(testFixtures(project(":core:keyvault")))
}
