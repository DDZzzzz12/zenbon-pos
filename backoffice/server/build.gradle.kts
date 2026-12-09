// :backoffice-server — the backoffice area's server tier (spec section 6, `<area>-<tier>`): routes, services and
// infrastructure of the backoffice features, extracted from :pos-server (Stage B2-5). :pos-server re-exports it with
// `api(projects.backofficeServer)`.
// No io.ktor.plugin here: the root build's `openApiRouteModules` wires the Ktor OpenAPI compiler
// plugin, as for :platform-server. Must NOT depend on :ecr-server, :fiscal-server or :accounting-server (R6).
plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    `java-library`
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-opt-in=kotlin.time.ExperimentalTime")
    }
}

// Test hooks widened from `internal` carry @TestOnlyApi (RequiresOptIn, ERROR level). Only test
// compilations opt in; main never does. TestOnlyApiGuardTest fails any build-file line that names it
// without naming a test compilation.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") { compilerOptions.optIn.add("org.example.project.utils.TestOnlyApi") }

// Dependencies: the edges the backoffice assume-graph carries (Stage B2-5).
dependencies {
    api(projects.backofficeData)
    api(projects.platformServer)
    api(projects.platformServerCommon)
    implementation(projects.platformMoney)
    implementation(projects.platformAudit)
    implementation(projects.fiscalExport)

    // Backoffice SQLDelight stores (export definitions, time tracking) on the :platform-db framework; brings
    // :platform-db as api.
    implementation(projects.backofficeSqldelight)
    // The statistics read model's shared queries (Statistics.sq) over the ecr tables; ecr's data tier (R6 allows it).
    implementation(projects.ecrSqldelight)

    // Libraries: the `external-imports` set for backoffice-server (starting set from :accounting-server).
    // Ktor server (io.ktor.server.*, io.ktor.http, io.ktor.utils)
    implementation(libs.ktor.serverCore)
    implementation(libs.ktor.serverAuth)
    implementation(libs.ktor.serializationKotlinxJson)

    // Koin (org.koin.ktor)
    implementation(libs.koin.core)
    implementation(libs.koin.ktor)

    // Serialization, DateTime, Coroutines (kotlinx.io arrives transitively with Ktor)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.coroutines.core)

    // Logging (org.slf4j)
    implementation(libs.logback)

    // Testing (same JUnit platform stack as :pos-server)
    testImplementation(libs.ktor.serverTestHost)
    testImplementation(libs.ktor.clientMock)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    // Two-engine schema parity and contract tests of the backoffice SQLDelight stores (embedded Postgres and
    // the SQLDelight JDBC/SQLite drivers come with it).
    testImplementation(projects.platformDbTesting)
    // Contract tests of the time-tracking repositories (wage types ...) run here with the backoffice Postgres schema.
    testImplementation(projects.backofficeTimetracking)
    // ExportResidualParityContract runs accounting's shared open queries (AllocationQueue.sq) against the export's
    // "Nur offene" toggles on both engines; test-only, backoffice may depend on the lower accounting data tier.
    testImplementation(projects.accountingSqldelight)
}

tasks.test {
    useJUnitPlatform {
        // Same as :pos-server: PostgreSQL-backed tests stay in :pos-server's postgresTest.
        excludeTags("postgres", "realdata")
    }
    // One test JVM, no forkEvery: the H2-era forkEvery = 5 was removed in S7 T10 (no measured time or memory effect).
    // The Postgres schema of the backoffice SQLDelight stores (scratch schema of the parity and contract
    // tests), as an absolute path: the test JVM's working directory is not something to rely on.
    val backofficePgSchema = rootProject.file("backoffice/pgcheck/sql/postgres-schema/org/example/project/backoffice/db/BackofficeSchema.sq")
    systemProperty("backoffice.pgSchema", backofficePgSchema.absolutePath)
    // A system property is not a task input: declare the file, so editing the schema re-runs the tests.
    inputs.file(backofficePgSchema).withPathSensitivity(PathSensitivity.RELATIVE)
    // The Postgres schema of the ecr tables, for the statistics repository contract (Statistics.sq reads them).
    val ecrPgSchema = rootProject.file("ecr/pgcheck/sql/postgres-schema/org/example/project/ecr/db/EcrSchema.sq")
    systemProperty("ecr.pgSchema", ecrPgSchema.absolutePath)
    inputs.file(ecrPgSchema).withPathSensitivity(PathSensitivity.RELATIVE)
}

// `Snapshots` re-records only when RECORD_SNAPSHOTS=true (see :pos-server for why it is a provider).
tasks.withType<Test>().configureEach {
    environment("RECORD_SNAPSHOTS", providers.environmentVariable("RECORD_SNAPSHOTS").getOrElse("false"))
}
