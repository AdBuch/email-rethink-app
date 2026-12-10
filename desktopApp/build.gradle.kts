plugins {
    kotlin("jvm")
    application
}

kotlin {
    jvmToolchain(17)
    sourceSets["main"].kotlin.srcDir(rootProject.file("shared/core-classify/src/demoMain/kotlin"))
}

dependencies {
    implementation(project(":shared:core-transport"))
    implementation(project(":shared:core-classify"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

application { mainClass.set("ch.emailrethink.desktop.MainKt") }
