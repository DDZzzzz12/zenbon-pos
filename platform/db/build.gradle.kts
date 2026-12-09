import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Thin database framework: the engine contracts (transactor, write lock, error mapping, engine SQL)
// and the SQLDelight column adapters shared by every SQLDelight-backed store.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    // The archive manifest (db.archive) is @Serializable.
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    android {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        namespace = "org.example.project.db"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
    }

    jvm {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    jvmToolchain(21)

    sourceSets {
        commonMain.dependencies {
            api(projects.platformMoney)
            api(libs.kotlinx.datetime)
            api(libs.kotlinx.serialization.json)
            api(libs.sqldelightRuntime)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmMain.dependencies {
            implementation(libs.sqldelightDriverSqlite)
            // Compile access to org.sqlite.Function for UnicodeLowerFunction; the sqldelight driver brings the same
            // version at runtime (3.51.3.0 on sqldelight 2.3.2), so this pins nothing new. Not in the version catalog.
            implementation("org.xerial:sqlite-jdbc:3.51.3.0")
            implementation(libs.sqldelightDriverJdbc)
            implementation(libs.postgresql)
        }
        androidMain.dependencies {
            implementation(libs.sqldelightDriverAndroid)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(projects.platformDbTesting)
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}
