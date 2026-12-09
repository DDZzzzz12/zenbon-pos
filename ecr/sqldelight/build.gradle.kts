import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// SQLDelight repositories of the ecr tables, on the :platform-db framework. One set of shared queries
// (sql/queries) runs on SQLite and PostgreSQL; the code is generated against the SQLite schema
// (sql/sqlite-schema), and :ecr-pgcheck validates the same queries against the Postgres schema.
// jvm = the server; android = an embedded server on the till.
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    alias(libs.plugins.sqldelight)
}

sqldelight {
    databases {
        create("EcrDatabase") {
            packageName.set("org.example.project.ecr.db")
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
        namespace = "org.example.project.ecr.db"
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
            // The catalog records (ProductCategoryRecord ...) the pilot repository returns.
            api(projects.ecrCatalogCore)
            // DatabaseEngine appears in the repositories' constructors and the adapters in the schema, hence api.
            api(projects.platformDb)
            // SystemRecords: the names of the system categories (PFAND, VOUCHER).
            implementation(projects.ecrApi)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test.junit5)
            implementation(libs.junit.jupiter)
            implementation(projects.platformDbTesting)
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}

// The Postgres schema of the ecr tables (scratch schema of the Postgres contract leg), as an absolute
// path: the test JVM's working directory is not something to rely on.
val ecrPgSchema = rootProject.file("ecr/pgcheck/sql/postgres-schema/org/example/project/ecr/db/EcrSchema.sq")

tasks.withType<Test> {
    useJUnitPlatform()
}

tasks.named<Test>("jvmTest") {
    // Invalid PostgreSQL in the shared queries must fail these tests: the check module compiles them
    // against the postgresql dialect.
    dependsOn(":ecr-pgcheck:generateMainEcrDatabaseInterface")
    systemProperty("ecr.pgSchema", ecrPgSchema.absolutePath)
    // A system property is not a task input: declare the file, so editing the schema re-runs the tests.
    inputs.file(ecrPgSchema).withPathSensitivity(PathSensitivity.RELATIVE)
}
