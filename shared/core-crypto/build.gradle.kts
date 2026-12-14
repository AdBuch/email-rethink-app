plugins { kotlin("multiplatform"); id("com.android.library") }
kotlin { androidTarget(); iosArm64(); iosSimulatorArm64() }
android { namespace = "ch.emailrethink.crypto"; compileSdk = 36; defaultConfig { minSdk = 29 } }
