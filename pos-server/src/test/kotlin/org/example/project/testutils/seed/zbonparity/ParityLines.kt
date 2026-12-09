package org.example.project.testutils.seed.zbonparity

import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * One recorded reference of a parity test (step 5 S4q): `key TAB value` per line. The reference side of the old
 * parity classes was an Exposed entity graph that no longer exists on TestDb, so its output was recorded once from the
 * H2/Exposed run (at `c01ede19b`) and committed under `src/test/resources/zbon-parity/`; the TestDb run renders the same
 * keys from the production record side and must equal the file. Never re-pin: a mismatch is a finding.
 *
 * [render] is the one text form (plain decimals keep their scale, so `1.5` and `1.5000` differ; enums by name;
 * list, pair, triple and map recursively), shared by the recording and the check.
 */
class ParityLines {
    private val lines = mutableListOf<String>()

    fun put(
        key: String,
        value: Any?,
    ) {
        require('\t' !in key && '\n' !in key) { "key: $key" }
        lines += "$key\t${render(value)}"
    }

    fun text(): String = lines.joinToString("\n", postfix = "\n")

    /** The check: the recorded file at [resource] (classpath, under `zbon-parity/`) equals these lines, line by line. */
    fun assertEqualsRecorded(resource: String) {
        val stream = checkNotNull(ParityLines::class.java.getResourceAsStream("/zbon-parity/$resource")) { "recorded file zbon-parity/$resource missing" }
        val expected =
            stream
                .bufferedReader()
                .use { it.readText() }
                .trimEnd('\n')
                .lines()
        assertEquals(expected, text().trimEnd('\n').lines(), "against the recorded zbon-parity/$resource")
    }

    companion object {
        fun render(value: Any?): String =
            when (value) {
                null -> "null"
                is BigDecimal -> value.toPlainString()
                is Enum<*> -> value.name
                is Pair<*, *> -> "(${render(value.first)}, ${render(value.second)})"
                is Triple<*, *, *> -> "(${render(value.first)}, ${render(value.second)}, ${render(value.third)})"
                is Map<*, *> -> value.entries.joinToString(", ", "{", "}") { "${render(it.key)}=${render(it.value)}" }
                is Iterable<*> -> value.joinToString(", ", "[", "]") { render(it) }
                else -> value.toString().replace("\n", "\\n").replace("\t", "\\t")
            }
    }
}
