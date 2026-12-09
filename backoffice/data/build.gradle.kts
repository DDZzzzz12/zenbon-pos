// :backoffice-data — the backoffice area's data tier (spec section 6, `<area>-<tier>`): record models and repository/service
// interfaces of the backoffice features, extracted from the former :core-data (deleted in Stage B2-5c).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // The backoffice api tier and the accounting, fiscal, ecr and platform data tiers — `api`: data-tier signatures expose their types.
    // No dependency on :shared, :core-data or any ecr/fiscal/accounting server module.
    api(projects.backofficeApi)
    api(projects.accountingData)
    api(projects.fiscalData)
    api(projects.ecrData)
    api(projects.platformData)

    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)

    // Logging
    implementation(libs.logback)

    // Tests
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-opt-in=kotlin.time.ExperimentalTime")
    }
}

tasks.test {
    useJUnitPlatform()
}
