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
    implementation("net.java.dev.jna:jna:5.17.0")
}

application { mainClass.set("ch.emailrethink.desktop.MainKt") }

val nativeLibrary = rootProject.file("rust/mail-transport/target/release/${System.mapLibraryName("mail_transport")}")
val nativeBuild = ":shared:core-transport:buildRustHostRelease"

distributions {
    main {
        contents {
            from(nativeLibrary) { into("lib/native") }
        }
    }
}
tasks.matching { it.name in setOf("installDist", "distZip", "distTar", "run") }.configureEach {
    dependsOn(nativeBuild)
}
tasks.named<JavaExec>("run") {
    systemProperty("emailrethink.developmentNativeDir", nativeLibrary.parentFile.absolutePath)
}
