package org.example.project.features.bill.mapper

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.enums.bill.BillKind
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.order.domain.repository.OrderItemRepository

/**
 * Batch loader for the visible links between related bills ([BillDto.BillRelationsDto]).
 *
 * Every link already exists as a foreign key — `deleted_bill_id` (Storno → original),
 * `deleting_reason` on the cancelled original, `rebooks_bill_id` (Neubuchung → stornoed original),
 * `clears_sales_invoice_id` (clearing → invoice → `sales_invoice.bill_id`) and the bill's items'
 * `duplicated_from_bill_id` (re-billed after a "re-open the table" Storno, [RebilledOriginals]). This
 * loader only reads them, through [bills] and [orderItems] (`Bill.sq`, `OrderItem.sq`), for a whole page of bills at
 * once: at most six SELECTs per 500 bills whatever the page size, never one per bill. The list endpoints call it once per page; the
 * single-bill read calls it with one id.
 *
 * Runs on the caller's transaction.
 */
class BillRelationLoader(
    private val bills: BillRepository,
    private val orderItems: OrderItemRepository,
) {
    /**
     * Relations of every bill in [billIds]. A bill id that does not exist maps to the default
     * (an ordinary sale with no links).
     */
    fun load(
        billIds: Collection<Long>,
        invoices: BillInvoiceLink,
    ): Map<Long, BillDto.BillRelationsDto> {
        if (billIds.isEmpty()) return emptyMap()
        val ids = billIds.distinct()
        val own = bills.ownLinks(ids).associateBy { it.id }
        val itemSources = orderItems.billSources(ids).mapValues { (_, sources) -> sources.toSet() }
        val rebilled =
            itemSources.mapValues { (id, sources) ->
                RebilledOriginals.of(rebooksId = null, itemSourceIds = sources).filter { it != own[id]?.rebooksBillId }
            }
        val parentNumbers =
            bills.numbersOf(
                own.values.mapNotNull { it.deletedBillId } + own.values.mapNotNull { it.rebooksBillId } + rebilled.values.flatten(),
            )
        val reversals = bills.reversalsOf(ids)
        val rebookings = bills.rebookedByOf(ids)
        val clearedBills = invoices.billLinksForInvoices(own.values.mapNotNull { it.clearsSalesInvoiceId })
        return ids.associateWith { id ->
            val links = own[id] ?: return@associateWith BillDto.BillRelationsDto()
            BillDto.BillRelationsDto(
                kind = kindOf(links),
                // A Storno bill carries the reason too; only the ORIGINAL is "cancelled".
                isCancelled = links.deletingReason != null && links.deletedBillId == null,
                reversesBill = links.deletedBillId?.let { linkTo(it, parentNumbers) },
                reversedBy = reversals[id],
                rebooksBill = links.rebooksBillId?.let { linkTo(it, parentNumbers) },
                rebookedBy = rebookings[id],
                clearsBill = links.clearsSalesInvoiceId?.let { clearedBills[it] },
                stornoReason = links.stornoReason.takeIf { links.deletedBillId != null },
                rebilledFromBills = rebilled[id].orEmpty().mapNotNull { linkTo(it, parentNumbers) },
                rebillIsPartial = rebilled[id].orEmpty().isNotEmpty() && null in itemSources[id].orEmpty(),
            )
        }
    }

    private fun kindOf(links: BillOwnLinks): BillKind =
        BillKind.of(
            reversesBill = links.deletedBillId != null,
            rebooksBill = links.rebooksBillId != null,
            clearsInvoice = links.clearsSalesInvoiceId != null,
        )

    private fun linkTo(
        billId: Long,
        numbers: Map<Long, String>,
    ): BillDto.BillLinkDto? = numbers[billId]?.let { BillDto.BillLinkDto(billId, it) }
}
