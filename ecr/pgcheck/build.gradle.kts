// Validation only. Compiles the SAME shared ecr queries (:ecr-sqldelight/sql/queries) against the
// PostgreSQL dialect, so invalid Postgres SQL fails the build. Its generated code is never used at
// runtime; sql/postgres-schema is also the scratch schema of the Postgres contract tests (passed to them
// as an absolute path through the `ecr.pgSchema` system property).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.sqldelight)
}

sqldelight {
    databases {
        create("EcrDatabase") {
            packageName.set("org.example.project.ecr.db")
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
    // The schema's column adapters name Decimal, LocalDateTime, LocalDate and LocalTime.
    implementation(projects.platformMoney)
    implementation(libs.kotlinx.datetime)
    implementation(libs.sqldelightDriverJdbc)
}
