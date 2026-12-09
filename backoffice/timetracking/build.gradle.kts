plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // Area api modules (DTOs, error types, enums)
    implementation(projects.platformApi)
    implementation(projects.backofficeApi)

    // Transactor (the service owns the transaction boundary)
    implementation(projects.platformDb)

    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)

    // Backoffice data tier (record models, repository and service interfaces)
    implementation(projects.backofficeData)

    // Backoffice SQLDelight stores and the :platform-db framework (Transactor, engine) they run on
    implementation(projects.backofficeSqldelight)
    implementation(projects.platformDb)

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

    // DateTime
    implementation(libs.kotlinx.datetime)

    // Logging
    implementation(libs.logback)
}

kotlin {
    jvmToolchain(21)
}
