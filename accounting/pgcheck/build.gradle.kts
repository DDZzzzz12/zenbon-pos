// Validation only. Compiles the SAME shared accounting queries (:accounting-sqldelight/sql/queries) against
// the PostgreSQL dialect, so invalid Postgres SQL fails the build. Its generated code is never used at
// runtime; sql/postgres-schema is also the scratch schema of the Postgres contract tests (passed to them
// as an absolute path through the `accounting.pgSchema` system property).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.sqldelight)
}

sqldelight {
    databases {
        create("AccountingDatabase") {
            packageName.set("org.example.project.accounting.db")
            dialect("app.cash.sqldelight:postgresql-dialect:${libs.versions.sqldelight.get()}")
            srcDirs.setFrom("../sqldelight/sql/queries", "sql/postgres-schema")
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        optIn.add("kotlin.uuid.ExperimentalUuidApi")
    }
}

dependencies {
    // The schema's column adapters name LocalDateTime.
    implementation(libs.kotlinx.datetime)
    // The accounting money/rate columns are `AS Decimal`.
    implementation(projects.platformMoney)
    implementation(libs.sqldelightDriverJdbc)
}
