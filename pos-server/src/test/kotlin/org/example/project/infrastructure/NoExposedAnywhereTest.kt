package org.example.project.infrastructure

import org.example.project.testutils.SourceRoots
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Exposed and H2 left the build in step 5 slice S7: the server runs on SQLDelight over `:platform-db`, and every test
 * database is embedded PostgreSQL or SQLite. This guard keeps both libraries out for good, on three levels:
 *
 * 1. no Kotlin file in any source set of any module (area folders and root modules, `ui/` and `pos-tse/` included)
 *    names the Exposed package;
 * 2. no build script declares an Exposed or H2 dependency;
 * 3. neither library is on this module's test runtime classpath, which is the union of every server module's, so a
 *    transitive re-entry through a third-party library fails here too.
 *
 * Replaces `FiscalEntitiesOutOfMainTest` (fiscal DAO entities out of main), which this guard makes moot: with no Exposed
 * on any source set there is no entity to keep out. This file is skipped by the source scan, and it builds the package
 * token by concatenation so that a plain text search for the package finds no hit here either.
 */
@DisplayName("Exposed and H2 stay out of the build")
class NoExposedAnywhereTest {
    private companion object {
        /** The Exposed package prefix, built so that this file does not contain it verbatim. */
        val EXPOSED_PACKAGE = "org.jetbrains." + "exposed"

        /**
         * Kotlin files under every module's `src/` on 2026-11-22 (6,885); a floor on the scan, not on the code. Raise it
         * freely, never lower it to make a failure go away.
         */
        const val MINIMUM_KOTLIN_FILES = 6_400

        /** `build.gradle.kts` and `settings.gradle.kts` files on 2026-11-22 (52); a floor on the scan. */
        const val MINIMUM_BUILD_SCRIPTS = 45

        /** Deepest directory level (below the repo root) a module's `build.gradle.kts` sits at today is 2; 3 leaves room. */
        const val MAX_BUILD_SCRIPT_DEPTH = 3

        /** Area folders whose children are modules; modules may also sit directly under the repo root. */
        val AREA_FOLDERS = listOf("platform", "accounting", "fiscal", "ecr", "backoffice", "ui")

        /** Directories never scanned: build output, npm trees, VCS and IDE metadata, and `.claude/` (it holds other worktrees). */
        val SKIPPED_DIRECTORIES = setOf("build", "node_modules", ".gradle", ".git", ".kotlin", ".claude", ".idea")

        /** A catalog accessor for either library (`libs.exposed.core`, `libs.h2`) or a raw coordinate of either. */
        val BUILD_SCRIPT_DECLARATION =
            Regex("""\blibs\.(?:exposed|h2)\b|\bcom\.h2database\b|${Regex.escape(EXPOSED_PACKAGE)}""")

        /** The classes whose presence proves the library is on the classpath. */
        val EXPOSED_TABLE_CLASS = "$EXPOSED_PACKAGE.v1.core.Table"
        const val H2_DRIVER_CLASS = "org.h2.Driver"

        fun namesExposed(line: String): Boolean = EXPOSED_PACKAGE in line

        fun declaresExposedOrH2(line: String): Boolean = BUILD_SCRIPT_DECLARATION.containsMatchIn(line)

        val repoRoot: File get() = SourceRoots.repoRoot

        val guardFile: File
            get() = File(repoRoot, "pos-server/src/test/kotlin/org/example/project/infrastructure/NoExposedAnywhereTest.kt")

        fun File.walkSkipping(): FileTreeWalk = walkTopDown().onEnter { it.name !in SKIPPED_DIRECTORIES }

        /** Every module directory holding a `src/` folder: children of the repo root and of each area folder. */
        fun moduleSourceDirs(): List<File> =
            (listOf(repoRoot) + AREA_FOLDERS.map { File(repoRoot, it) })
                .flatMap { parent -> parent.listFiles()?.toList().orEmpty() }
                .map { File(it, "src") }
                .filter { it.isDirectory }

        fun kotlinFiles(): List<File> =
            moduleSourceDirs()
                .flatMap { src -> src.walkSkipping().filter { it.isFile && it.extension == "kt" }.toList() }
                .distinctBy { it.canonicalPath }

        fun buildScripts(): List<File> =
            repoRoot
                .walkSkipping()
                .maxDepth(MAX_BUILD_SCRIPT_DEPTH + 1)
                .filter { it.isFile && (it.name == "build.gradle.kts" || it.name == "settings.gradle.kts") }
                .plus(File(repoRoot, "gradle").listFiles()?.filter { it.isFile && it.name.endsWith(".gradle.kts") }.orEmpty())
                .distinctBy { it.canonicalPath }
                .toList()

        /** `path:line: text` for every line of [files] that [flags]. */
        fun offendingLines(
            files: List<File>,
            flags: (String) -> Boolean,
        ): List<String> =
            files
                .flatMap { file ->
                    file.readLines().mapIndexedNotNull { index, line ->
                        if (flags(line)) "${file.relativeTo(repoRoot).invariantSeparatorsPath}:${index + 1}: ${line.trim()}" else null
                    }
                }.sorted()
    }

    @Test
    fun `no Kotlin source imports or names Exposed`() {
        val files = kotlinFiles()
        SourceRoots.requireScanned("NoExposedAnywhereTest", files.size, MINIMUM_KOTLIN_FILES)
        assertTrue(files.any { it.canonicalPath == guardFile.canonicalPath }, "the scan does not reach this guard's own file: misrooted")
        val scanned = files.filterNot { it.canonicalPath == guardFile.canonicalPath }
        assertEquals(emptyList(), offendingLines(scanned, ::namesExposed), "Kotlin lines naming $EXPOSED_PACKAGE")
    }

    @Test
    fun `the source scan reaches every area and the root modules`() {
        val modules = kotlinFiles().map { it.relativeTo(repoRoot).invariantSeparatorsPath.substringBefore("/src/") }.toSet()
        val expected = listOf("pos-server", "pos-tse", "platform/data", "ecr/data", "fiscal/server", "accounting/server", "backoffice/server", "ui/till")
        expected.forEach { assertTrue(it in modules, "the source scan does not reach $it") }
    }

    @Test
    fun `no build script declares Exposed or H2`() {
        val scripts = buildScripts()
        SourceRoots.requireScanned("NoExposedAnywhereTest (build scripts)", scripts.size, MINIMUM_BUILD_SCRIPTS)
        assertTrue(File(repoRoot, "pos-tse/build.gradle.kts") in scripts, "the build-script scan does not reach pos-tse")
        assertEquals(emptyList(), offendingLines(scripts, ::declaresExposedOrH2), "build-script lines declaring Exposed or H2")
    }

    @Test
    fun `neither library is on the runtime classpath`() {
        assertThrows<ClassNotFoundException>("Exposed is on the test runtime classpath") { Class.forName(EXPOSED_TABLE_CLASS) }
        assertThrows<ClassNotFoundException>("H2 is on the test runtime classpath") { Class.forName(H2_DRIVER_CLASS) }
    }

    @Test
    fun `pattern flags Exposed in an import, a qualified type and a string`() {
        val flagged =
            listOf(
                "import $EXPOSED_PACKAGE.v1.core.Table",
                "val table: $EXPOSED_PACKAGE.v1.core.Table = TODO()",
                "val name = \"$EXPOSED_PACKAGE.v1.jdbc.Database\"",
            )
        flagged.forEach { assertTrue(namesExposed(it), "not flagged: $it") }
        listOf("import org.jetbrains.kotlin.Foo", "val exposedCount = 1", "// Exposed was removed").forEach {
            assertFalse(namesExposed(it), "flagged: $it")
        }
    }

    @Test
    fun `pattern flags Exposed and H2 declarations in a build script`() {
        val flagged =
            listOf(
                "    api(libs.exposed.core)",
                "    implementation(libs.exposed.kotlinDatetime)",
                "    testImplementation(libs.h2)",
                "    testImplementation(\"com.h2database:h2:2.4.240\")",
                "    implementation(\"$EXPOSED_PACKAGE:exposed-jdbc:1.3.1\")",
            )
        flagged.forEach { assertTrue(declaresExposedOrH2(it), "not flagged: $it") }
        listOf("    implementation(libs.hikaricp)", "    implementation(libs.h2o)", "    // the H2 days are over").forEach {
            assertFalse(declaresExposedOrH2(it), "flagged: $it")
        }
    }
}
