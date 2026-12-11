plugins { kotlin("multiplatform"); id("com.android.library") }

val rustDir = rootProject.layout.projectDirectory.dir("rust/mail-transport")
val scriptsDir = rootProject.layout.projectDirectory.dir("scripts")
val rustJniLibsDir = layout.buildDirectory.dir("rustJniLibs")
val uniffiKotlinDir = layout.buildDirectory.dir("generated/uniffi/kotlin")

fun Exec.rustInputs() {
    inputs.dir(rustDir.dir("src"))
    inputs.dir(rustDir.dir("vendor"))
    inputs.files(rustDir.file("Cargo.toml"), rustDir.file("Cargo.lock"), rustDir.file("uniffi.toml"), rustDir.file("rust-toolchain.toml"))
}

// Rust-Kern für Android bauen (ADR-006). Benötigt cargo-ndk und das Android NDK.
val buildRustAndroid by tasks.registering(Exec::class) {
    group = "rust"
    description = "Baut libmail_transport.so für arm64-v8a und x86_64."
    rustInputs()
    inputs.file(scriptsDir.file("build-rust-android.sh"))
    outputs.dir(rustJniLibsDir)
    commandLine(scriptsDir.file("build-rust-android.sh").asFile.absolutePath, rustJniLibsDir.get().asFile.absolutePath)
}

// Der Debug-Host-Build liefert die Metadaten für UniFFI.
// Invoke cargo directly, since Windows can resolve "bash" to the WSL shim.
val desktopLibrary = System.mapLibraryName("mail_transport")
val hostLibrary = rustDir.file("target/debug/$desktopLibrary")
val buildRustHost by tasks.registering(Exec::class) {
    group = "rust"
    rustInputs()
    outputs.file(hostLibrary)
    workingDir(rustDir.asFile)
    commandLine("cargo", "build", "--locked", "--lib")
}

val generateUniffiKotlin by tasks.registering(Exec::class) {
    group = "rust"
    description = "Erzeugt die UniFFI-Kotlin-Bindings."
    rustInputs()
    dependsOn(buildRustHost)
    inputs.file(hostLibrary)
    outputs.dir(uniffiKotlinDir)
    workingDir(rustDir.asFile)
    commandLine(
        "cargo", "run", "--locked", "--features", "bindgen", "--bin", "uniffi-bindgen", "--",
        "generate", "--library", hostLibrary.asFile.absolutePath, "--language", "kotlin",
        "--out-dir", uniffiKotlinDir.get().asFile.absolutePath, "--no-format",
    )
}

// JNA loads the native library from a host-specific resource inside the JVM jar.
val desktopNativeDir = layout.buildDirectory.dir("desktopNative")
val desktopPlatform = System.getProperty("os.name").lowercase()
val desktopArch = when (System.getProperty("os.arch").lowercase()) {
    "amd64", "x86_64" -> "x86-64"
    "aarch64", "arm64" -> "aarch64"
    else -> System.getProperty("os.arch")
}
val desktopPrefix = when {
    desktopPlatform.startsWith("windows") -> "win32-$desktopArch"
    desktopPlatform.startsWith("mac") -> "darwin-$desktopArch"
    else -> "linux-$desktopArch"
}
val releaseHostLibrary = rustDir.file("target/release/$desktopLibrary")
val buildRustHostRelease by tasks.registering(Exec::class) {
    group = "rust"
    rustInputs()
    outputs.file(releaseHostLibrary)
    workingDir(rustDir.asFile)
    commandLine("cargo", "build", "--locked", "--release", "--lib")
}

val stageDesktopNative by tasks.registering(Sync::class) {
    dependsOn(buildRustHostRelease)
    into(desktopNativeDir)
    into(desktopPrefix) { from(releaseHostLibrary) }
    doLast {
        check(desktopNativeDir.get().asFile.resolve("$desktopPrefix/$desktopLibrary").isFile) {
            "Die native Desktop-Bibliothek fehlt: $desktopLibrary"
        }
    }
}

kotlin {
    androidTarget()
    jvm()
    iosArm64()
    iosSimulatorArm64()
    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        }
        androidMain {
            kotlin.srcDir("src/jvmSharedMain/kotlin")
            kotlin.srcDir(generateUniffiKotlin)
            dependencies {
                implementation("net.java.dev.jna:jna:5.17.0@aar")
            }
        }
        val jvmTest by getting {
            dependencies { implementation(kotlin("test")) }
        }
        jvmMain {
            kotlin.srcDir("src/jvmSharedMain/kotlin")
            kotlin.srcDir(generateUniffiKotlin)
            resources.srcDir(stageDesktopNative)
            dependencies {
                implementation("net.java.dev.jna:jna:5.17.0")
            }
        }
    }
}

android {
    namespace = "ch.emailrethink.transport"
    compileSdk = 35
    defaultConfig { minSdk = 29 }
    sourceSets["main"].jniLibs.srcDir(rustJniLibsDir)
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(buildRustAndroid) }
tasks.named("preBuild") { dependsOn(buildRustAndroid, generateUniffiKotlin) }
