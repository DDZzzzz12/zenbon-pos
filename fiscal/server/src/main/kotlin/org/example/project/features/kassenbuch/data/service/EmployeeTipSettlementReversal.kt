package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.models.NewEmployeeTipPayout
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.mapper.toStatusDto
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * A requested storno of one [TipPayoutMethod.BANK_PAYROLL] settlement (F59, option C): row
 * [payoutId] of closing [zBonId].
 *
 * The same rules as a cash payout's storno ([EmployeeTipPayoutReversal]) — append-only, a second row
 * pointing at the settlement through `reverses_payout_id`, once only (the unique index is the
 * structural backstop), the amount open again — minus the Kassenbuch entry: the settlement moved no
 * cash, so its storno moves none either. Every function needs an ambient transaction; the caller
 * holds `FiscalLocks.CASH_LEDGER`.
 *
 * The payout rows are read and written through [payouts], the closing through [zBons], the position through [ledger].
 */
internal class EmployeeTipSettlementReversal(
    val zBonId: Long,
    val payoutId: Long,
    private val payouts: EmployeeTipPayoutRepository,
    private val zBons: ZBonRecordRepository,
    private val ledger: EmployeeTipPayoutLedger,
) {
    /** The settlement row being reversed. */
    data class Settlement(
        val employeeId: UUID,
        val amount: BigDecimal,
    )

    /**
     * The settlement, after asserting it is one: 404 for an unknown closing; 409
     * [PosErrorCode.ZBON_TIP_PAYOUT_NOT_A_PAYOUT] when [payoutId] is not a bank/payroll settlement of
     * that closing (a cash payout, a reversal row, another closing's row); 409
     * [PosErrorCode.ZBON_TIP_PAYOUT_ALREADY_REVERSED] when it was stornoed already.
     */
    fun requireSettlement(): Settlement {
        zBons.findById(zBonId)
            ?: throw PosException(PosErrorCode.ZBON_NOT_FOUND, HttpStatusCode.NotFound, "ZBon with id=$zBonId not found")
        val row =
            payouts.openSettlement(zBonId, payoutId)
                ?: throw PosException(
                    PosErrorCode.ZBON_TIP_PAYOUT_NOT_A_PAYOUT,
                    HttpStatusCode.Conflict,
                    "Tip payout $payoutId is not a bank/payroll settlement of Z-Bon id=$zBonId",
                )
        if (payouts.reversalOf(payoutId) != null) {
            throw PosException(
                PosErrorCode.ZBON_TIP_PAYOUT_ALREADY_REVERSED,
                HttpStatusCode.Conflict,
                "Tip settlement $payoutId has already been reversed",
            )
        }
        return Settlement(employeeId = row.employeeId, amount = row.amount)
    }

    /** Re-checks, then writes the reversal row. @return its id and the settlement it reversed. */
    fun reverse(createdBy: UUID): Pair<Long, Settlement> {
        val settlement = requireSettlement()
        val id =
            payouts.insert(
                NewEmployeeTipPayout(
                    zBonId = zBonId,
                    employeeId = settlement.employeeId,
                    kassenbuchHeaderId = null,
                    method = TipPayoutMethod.BANK_PAYROLL,
                    amount = settlement.amount,
                    createdBy = createdBy,
                    createdAt = currentTimeStamp(),
                    reversesPayoutId = payoutId,
                ),
            )
        return id to settlement
    }

    /** The employee's position after the storno — the freed amount is open again. */
    fun currentStatus(employeeId: UUID): ZBonDto.EmployeeTipPayoutStatusDto {
        val zBon = zBons.findById(zBonId) ?: error("ZBon $zBonId vanished after its tip settlement storno")
        return ledger.positionOf(zBon, employeeId)?.toStatusDto()
            ?: error("Employee $employeeId lost their tip position in Z-Bon $zBonId")
    }
}
