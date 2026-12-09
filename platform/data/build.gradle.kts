// :platform-data — the platform area's data tier (spec section 6, `<area>-<tier>`): record models and
// repository/service interfaces of the platform features, extracted from :core-data (Stage B2-1b, Task 8).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // The platform api tier (DTOs, error types, enums) — `api`: data-tier signatures expose its types.
    api(projects.platformApi)

    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)

    // Database engine framework and the platform SQLDelight queries: the audit write side
    // (AuditWriteRepository, AuditActorLookup) runs on them; brings :platform-money (Decimal) via :platform-db.
    implementation(projects.platformDb)
    implementation(projects.platformSqldelight)

    // PostgreSQL (for ExceptionConverter PSQLException handling)
    implementation(libs.postgresql)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)

    // Logging
    implementation(libs.logback)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-opt-in=kotlin.time.ExperimentalTime")
    }
}
