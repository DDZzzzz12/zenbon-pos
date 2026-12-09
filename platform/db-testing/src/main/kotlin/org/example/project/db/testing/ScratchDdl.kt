package org.example.project.db.testing

import java.io.File

/** Turns a SQLDelight `.sq` file into executable DDL: drops `import` lines and `AS <Type>` annotations. */
object ScratchDdl {
    private val asAnnotation = Regex("""\s+AS\s+\w+""")

    fun fromSq(sqFile: File): String =
        sqFile
            .readLines()
            .filterNot { it.startsWith("import") }
            .joinToString("\n")
            .replace(asAnnotation, "")
}
