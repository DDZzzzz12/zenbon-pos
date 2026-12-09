// :ecr-data — the ecr area's data tier (spec section 6, `<area>-<tier>`): record models and repository/service
// interfaces of the ecr features, extracted from :core-data (Stage B2-2, Task B3).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

dependencies {
    // The ecr api tier (DTOs, enums) and the platform data tier — `api`: data-tier signatures expose their types.
    api(projects.ecrApi)
    api(projects.platformData)
    // The :platform-db framework (LockKey for EcrLocks; DatabaseEngine in the repository interfaces) and
    // the money kernel (records carry Decimal) — `api`: both appear in this tier's signatures.
    api(projects.platformDb)
    api(projects.platformMoney)

    // Server-common utilities (dbQuery, formatters, error handling)
    implementation(projects.platformServerCommon)

    // Existing ecr leaf modules and the fiscal process-data module the ecr repositories use
    implementation(projects.ecrReceipt)
    implementation(projects.fiscalProcessData)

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
