plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // Platform api tier (audit/setup DTOs, error types, enums) — not the residual :shared blob.
    implementation(projects.platformApi)

    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)

    // Database framework and the platform SQLDelight queries (EntryLogRepositoryImpl)
    implementation(projects.platformDb)
    implementation(projects.platformSqldelight)

    // Platform data tier (audit/employee record models, service/repo interfaces) — not the residual
    // :core-data blob.
    implementation(projects.platformData)

    // Ktor (for route definitions)
    implementation(libs.ktor.serverCore)
    implementation(libs.ktor.serverAuth)
    implementation(libs.ktor.serverAuthJwt)
    implementation(libs.ktor.serverContentNegotiation)
    implementation(libs.ktor.serializationKotlinxJson)

    // Koin
    implementation(libs.koin.core)
    implementation(libs.koin.ktor)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)

    // Logging
    implementation(libs.logback)
}

kotlin {
    jvmToolchain(21)
}
