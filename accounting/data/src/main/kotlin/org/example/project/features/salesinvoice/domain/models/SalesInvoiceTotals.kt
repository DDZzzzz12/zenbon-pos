package org.example.project.features.salesinvoice.domain.models

import java.math.BigDecimal

/**
 * The nine money columns of a `sales_invoice` row, each nullable and at scale 4: BT-106 [lineNetTotal], BT-107
 * [allowanceTotal], BT-108 [chargeTotal], BT-109 [taxExclusiveTotal], BT-110 [taxTotal], BT-112 [taxInclusiveTotal],
 * BT-113 [prepaidAmount], BT-115 [amountDue] and the residual [openAmount] the allocation writer maintains.
 */
data class SalesInvoiceTotals(
    val lineNetTotal: BigDecimal? = null,
    val allowanceTotal: BigDecimal? = null,
    val chargeTotal: BigDecimal? = null,
    val taxExclusiveTotal: BigDecimal? = null,
    val taxTotal: BigDecimal? = null,
    val taxInclusiveTotal: BigDecimal? = null,
    val prepaidAmount: BigDecimal? = null,
    val amountDue: BigDecimal? = null,
    val openAmount: BigDecimal? = null,
)
