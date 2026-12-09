package org.example.project.features.salesinvoice.domain.models

import kotlinx.datetime.LocalDateTime

/**
 * The Ausgangsrechnungen list filter. A null field is no filter. [open] narrows to ISSUED rows with a positive
 * residual (the shared open predicate); [overdueBefore] additionally requires a due date strictly before it (the
 * caller passes the start of today, and sets [open] too: overdue implies open).
 */
data class SalesInvoiceListFilter(
    val status: String? = null,
    val invoiceTypeCode: String? = null,
    val open: Boolean = false,
    val overdueBefore: LocalDateTime? = null,
    val debtorId: Long? = null,
)
