import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// SQLDelight stores of the backoffice tables (custom export definitions, time tracking), on the
// :platform-db framework. One set of shared queries (sql/queries) runs on SQLite and PostgreSQL; the code
// is generated against the SQLite schema (sql/sqlite-schema), and :backoffice-pgcheck validates the same
// queries against the Postgres schema. jvm = the server; android = an embedded server on the till.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    alias(libs.plugins.sqldelight)
}

sqldelight {
    databases {
        create("BackofficeDatabase") {
            packageName.set("org.example.project.backoffice.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:${libs.versions.sqldelight.get()}")
            srcDirs.setFrom("sql/queries", "sql/sqlite-schema")
        }
    }
}

kotlin {
    android {
        @OptIn(ExperimentalKotlinGradlePluginApi::class)
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        namespace = "org.example.project.backoffice.db"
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
        all {
            // The generated schema classes carry kotlin.uuid.Uuid (uuid columns).
            languageSettings.optIn("kotlin.uuid.ExperimentalUuidApi")
        }
        commonMain.dependencies {
            // DatabaseEngine appears in the stores' constructors and the adapters in the schema, hence api.
            api(projects.platformDb)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(projects.platformDbTesting)
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// Invalid PostgreSQL in the shared queries must fail these tests: the check module compiles them against
// the postgresql dialect.
tasks.named("jvmTest") { dependsOn(":backoffice-pgcheck:generateMainBackofficeDatabaseInterface") }
