plugins { kotlin("multiplatform"); id("com.android.library") }

kotlin {
    androidTarget()
    jvm()
    iosArm64()
    iosSimulatorArm64()
    sourceSets {
        commonMain.dependencies { api(project(":shared:core-transport")) }
        androidMain { kotlin.srcDir("src/jvmSharedMain/kotlin") }
        jvmMain { kotlin.srcDir("src/jvmSharedMain/kotlin") }
        jvmTest {
            kotlin.srcDir("src/demoMain/kotlin")
            dependencies { implementation(kotlin("test")) }
        }
    }
}

android { namespace = "ch.emailrethink.classify"; compileSdk = 35; defaultConfig { minSdk = 29 } }
