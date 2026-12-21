plugins {
    kotlin("multiplatform")
    id("com.android.library")
    id("app.cash.sqldelight")
}

kotlin {
    androidTarget()
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            // Gemeinsames Framework für die iOS-App: Speicher + Transport-Typen.
            baseName = "Shared"
            // Statisch, damit die App SQLCipher (statt der System-SQLite) dazulinkt (ADR-007).
            isStatic = true
            export(project(":shared:core-transport"))
            export(project(":shared:core-classify"))
        }
    }
    sourceSets {
        commonMain.dependencies {
            api(project(":shared:core-transport"))
            api(project(":shared:core-classify"))
            implementation("app.cash.sqldelight:runtime:2.4.1")
        }
        androidMain.dependencies {
            implementation("app.cash.sqldelight:android-driver:2.4.1")
            implementation("net.zetetic:sqlcipher-android:4.22.0@aar")
            implementation("androidx.sqlite:sqlite:2.7.1")
        }
        iosMain.dependencies {
            implementation("app.cash.sqldelight:native-driver:2.4.1")
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("app.cash.sqldelight:sqlite-driver:2.4.1")
            }
        }
    }
}

android {
    namespace = "ch.emailrethink.store"
    compileSdk = 36
    defaultConfig { minSdk = 29 }
}

sqldelight {
    databases {
        create("MailDatabase") {
            packageName.set("ch.emailrethink.store.db")
            // Prüft sämtliche Migrationen 1–5 gegen die ursprüngliche Schema-Datenbank.
            schemaOutputDirectory.set(file("src/commonMain/sqldelight/databases"))
            verifyMigrations.set(true)
            // Upserts (ON CONFLICT … DO UPDATE) brauchen mindestens den Dialekt 3.24.
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:2.4.1")
        }
    }
    // Auf iOS wird SQLCipher von der App gelinkt, nicht die unverschlüsselte System-SQLite.
    linkSqlite.set(false)
}
