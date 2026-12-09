plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // Server-common utilities (dbQuery, formatters, error handling, auth utilities)
    implementation(projects.platformServerCommon)

    // The ecr data tier (record models, repository and service interfaces; re-exports :ecr-api and :platform-data)
    implementation(projects.ecrData)

    // The ecr SQLDelight queries and the database engine framework they run on
    implementation(projects.ecrSqldelight)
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

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)

    // DateTime
    implementation(libs.kotlinx.datetime)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Logging
    implementation(libs.logback)
}

kotlin {
    jvmToolchain(21)
}
