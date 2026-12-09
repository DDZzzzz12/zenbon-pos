package org.example.project.db.archive

/** Where a backup goes: one entry per table, its canonical CSV text (header first) handed over in chunks. */
fun interface ArchiveSink {
    fun table(
        name: String,
        write: ((String) -> Unit) -> Unit,
    )
}
