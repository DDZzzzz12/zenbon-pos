// Two-engine test harness (embedded Postgres + temp SQLite files + schema parity). Consumed ONLY via testImplementation.
plugins {
    alias(libs.plugins.kotlinJvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(projects.platformDb)
    api(libs.embedded.postgres) {
        exclude(group = "io.zonky.test.postgres", module = "embedded-postgres-binaries-linux-amd64-alpine")
        exclude(group = "io.zonky.test.postgres", module = "embedded-postgres-binaries-darwin-amd64")
        exclude(group = "io.zonky.test.postgres", module = "embedded-postgres-binaries-windows-amd64")
    }
    api(libs.junit.jupiter)
    api(libs.sqldelightDriverSqlite)
    api(libs.sqldelightDriverJdbc)
    api(libs.postgresql)
    runtimeOnly(libs.embedded.postgres.binaries.linux.amd64)
    runtimeOnly(libs.embedded.postgres.binaries.darwin.amd64)

    testImplementation(libs.kotlin.test.junit5)
    // BaselineColumnsTest reads the schema snapshot from :platform-server's main resources; a resource directory, not a
    // project dependency (this module sits below :platform-server).
    testRuntimeOnly(files(rootProject.file("platform/server/src/main/resources")))
}

tasks.withType<Test> {
    useJUnitPlatform()
}
