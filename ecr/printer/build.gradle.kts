plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)
    implementation(projects.ecrReceipt)

    // The printer core (ESC/POS emitter, enums, utils, BaseDocumentFormatter); re-exported so formatter subclasses elsewhere still compile
    api(projects.ecrPrinterCore)

    // The ecr data tier (record models, repository and service interfaces; re-exports :ecr-api and :platform-data)
    implementation(projects.ecrData)

    // The ecr SQLDelight database (the printer repositories run its queries) and the :platform-db framework
    // (Transactor the service runs in); pos-server binds them over the database engine.
    implementation(projects.ecrSqldelight)
    implementation(projects.platformDb)

    // IPP Printer Discovery & Communication
    implementation(libs.ipp.client)

    // mDNS/DNS-SD Discovery (cross-platform IPP printer discovery without CUPS)
    implementation(libs.jmdns)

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

    // Tests
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    jvmToolchain(21)
}
