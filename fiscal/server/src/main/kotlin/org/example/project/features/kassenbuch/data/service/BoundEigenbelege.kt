package org.example.project.features.kassenbuch.data.service

import org.example.project.features.kassenbuch.domain.models.EigenbelegContent
import org.example.project.features.kassenbuch.domain.models.RenderedEigenbeleg
import org.example.project.features.kassenbuch.domain.service.KassenbuchDocuments

/**
 * The closing's [InClosingEigenbelege]: the Eigenbelege [rendered] before its transaction, in booking order, handed
 * out one by one. Each [documentFor] takes the next rendered Eigenbeleg, checks that the writer asks for exactly that
 * content, and records its `documents` row there and then, so the document ids are assigned in the order base
 * assigned them.
 *
 * A content that differs is an [IllegalStateException] (a 500; the closing's transaction rolls back), not a restart:
 * the closing compares its whole forecast with what it rendered before its first insert, under `CASH_LEDGER` in one
 * REPEATABLE READ snapshot, so a writer that asks for something else means the forecast and the writer disagree, a
 * defect to surface rather than contention to retry.
 */
class BoundEigenbelege(
    private val rendered: List<RenderedEigenbeleg>,
    private val documents: KassenbuchDocuments,
) : InClosingEigenbelege {
    private var used = 0

    override fun documentFor(content: EigenbelegContent): Long {
        val next = rendered.getOrNull(used)
        check(next != null && next.content == content) {
            "In-closing Eigenbeleg ${used + 1} differs from the one rendered before the closing's transaction: " +
                "the writer asked for $content, the forecast rendered ${next?.content}"
        }
        used += 1
        return documents.recordEigenbeleg(next)
    }

    /** Checks that every rendered Eigenbeleg was taken by a writer. */
    fun requireAllUsed() {
        check(used == rendered.size) {
            "The closing rendered ${rendered.size} Eigenbelege before its transaction, but its writers took $used"
        }
    }
}
