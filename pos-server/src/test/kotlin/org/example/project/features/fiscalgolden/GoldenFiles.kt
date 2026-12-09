package org.example.project.features.fiscalgolden

import org.example.project.db.EngineKind
import org.example.project.testutils.Snapshots
import org.example.project.testutils.SourceRoots
import org.example.project.testutils.TestEngines
import java.io.File

/**
 * Byte goldens of the fiscal output under `pos-server/src/test/resources/fiscal-golden/`.
 *
 * A golden is (re)written only when the environment variable [Snapshots.RECORD_FLAG] is `true`;
 * otherwise a missing file fails, so the run that should check a golden can never create it. The
 * directory carries `* -text` in its `.gitattributes`, so CRLF and every other byte survives a
 * checkout. Re-recording means the fiscal output changed: never without the parent session's OK.
 */
object GoldenFiles {
    private val root: File by lazy { File(SourceRoots.repoRoot, "pos-server/src/test/resources/fiscal-golden") }

    /** Compares [actual] with the golden [name] byte for byte, or records it. */
    fun assertBytes(
        name: String,
        actual: ByteArray,
    ) {
        val file = File(root, name)
        if (recording(System.getenv(Snapshots.RECORD_FLAG) == "true", TestEngines.current)) {
            file.parentFile.mkdirs()
            file.writeBytes(actual)
            return
        }
        if (!file.isFile) throw AssertionError("golden $name is missing (${file.absolutePath}); record it with ${Snapshots.RECORD_FLAG}=true")
        val expected = file.readBytes()
        if (!expected.contentEquals(actual)) throw AssertionError("golden $name differs: ${firstDifference(expected, actual)}")
    }

    /** Whether this run records: only the Postgres leg may; a record request on another engine fails before anything is written. */
    internal fun recording(
        recordRequested: Boolean,
        engine: EngineKind,
    ): Boolean {
        if (recordRequested && engine != EngineKind.POSTGRES) {
            throw IllegalStateException("goldens are recorded only from the Postgres leg (pos.test.engine=$engine); unset ${Snapshots.RECORD_FLAG}")
        }
        return recordRequested
    }

    /** [assertBytes] of [actual]'s UTF-8 bytes, nothing added or removed. */
    fun assertText(
        name: String,
        actual: String,
    ) = assertBytes(name, actual.toByteArray(Charsets.UTF_8))

    /** Runs every check and fails once, naming every golden that differs, not only the first. */
    fun assertAll(checks: List<() -> Unit>) {
        val failures =
            checks.mapNotNull { check ->
                try {
                    check()
                    null
                } catch (e: AssertionError) {
                    e.message ?: e.toString()
                }
            }
        if (failures.isNotEmpty()) throw AssertionError("${failures.size} golden file(s) differ:\n" + failures.joinToString("\n"))
    }

    /** The first line (1-based) on which [expected] and [actual] differ, CR shown as `\r`. */
    private fun firstDifference(
        expected: ByteArray,
        actual: ByteArray,
    ): String {
        val want = linesOf(expected)
        val got = linesOf(actual)
        val index = (0 until maxOf(want.size, got.size)).first { want.getOrNull(it) != got.getOrNull(it) }
        return "first difference on line ${index + 1}:\n  expected: ${want.getOrNull(index) ?: "<end of file>"}\n" +
            "  actual:   ${got.getOrNull(index) ?: "<end of file>"}"
    }

    /** Lines split on LF only, so a CR stays inside its line and is shown as `\r`. */
    private fun linesOf(bytes: ByteArray): List<String> =
        String(bytes, Charsets.ISO_8859_1)
            .split("\n")
            .map { String(it.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8).replace("\r", "\\r") }
}
