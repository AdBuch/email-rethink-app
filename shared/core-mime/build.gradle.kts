plugins { kotlin("multiplatform"); id("com.android.library") }
kotlin { androidTarget(); iosArm64(); iosSimulatorArm64() }
android { namespace = "ch.emailrethink.mime"; compileSdk = 37; defaultConfig { minSdk = 29 } }
