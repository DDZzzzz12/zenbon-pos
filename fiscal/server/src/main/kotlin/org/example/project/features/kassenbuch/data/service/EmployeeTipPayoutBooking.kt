package org.example.project.features.kassenbuch.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.core.error.PosErrorCode
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.models.NewEmployeeTipPayout
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.mapper.toStatusDto
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.formatter.toDecimalString
import java.math.BigDecimal
import java.util.UUID

/**
 * One requested employee-tip payout: [amount] of [employeeId]'s tips from closing [zBonId].
 *
 * Owns the payout's guards and its link row; the cash movement itself is booked by
 * `KassenbuchServiceImpl.payOutEmployeeTip` through the ordinary signed Kassenbuch path. The same
 * [requirePayable] runs twice — once up front, so a refused payout costs no Eigenbeleg, and again
 * under the Kassenbuch advisory lock via [hook], which is the check that actually holds against a
 * concurrent payout. Every function needs an ambient transaction except [parse].
 *
 * The payout rows and the employee are read and written through [Sources.payouts] and [Sources.employees], the
 * closing through [Sources.zBons], the position through [Sources.ledger].
 */
internal class EmployeeTipPayoutBooking private constructor(
    val zBonId: Long,
    val employeeId: UUID,
    val amount: BigDecimal,
    private val sources: Sources,
) {
    /** What a payout reads and writes, in the caller's transaction. */
    data class Sources(
        val payouts: EmployeeTipPayoutRepository,
        val employees: EmployeeRepository,
        val zBons: ZBonRecordRepository,
        val ledger: EmployeeTipPayoutLedger,
    )

    /**
     * The employee's position BEFORE this payout, after asserting the payout fits in it.
     *
     * 404 when the closing or the employee does not exist; 409 [PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE]
     * when the closing is not payable at all or the employee holds no employee tip in it; 409
     * [PosErrorCode.ZBON_TIP_PAYOUT_EXCEEDS_REMAINING] when [amount] is more than is left.
     */
    fun requirePayable(): EmployeeTipPayoutLedger.Position {
        val zBon =
            sources.zBons.findById(zBonId)
                ?: throw PosException(PosErrorCode.ZBON_NOT_FOUND, HttpStatusCode.NotFound, "ZBon with id=$zBonId not found")
        sources.employees.getEmployeeById(employeeId)
            ?: throw PosException(PosErrorCode.EMPLOYEE_NOT_FOUND, HttpStatusCode.NotFound, "Employee not found: $employeeId")
        if (!sources.ledger.isPayable(zBon)) {
            throw notAvailable(
                "Z-Bon ${zBon.zbonNummer} predates employee-tip bookings: its tips were booked as " +
                    "turnover, so they cannot be paid out through the till",
            )
        }
        val position =
            sources.ledger.positionOf(zBon, employeeId)
                ?: throw notAvailable("Employee $employeeId has no employee tip in Z-Bon ${zBon.zbonNummer}")
        if (amount > position.remaining) {
            throw PosException(
                PosErrorCode.ZBON_TIP_PAYOUT_EXCEEDS_REMAINING,
                HttpStatusCode.Conflict,
                "Tip payout ${amount.toDecimalString()} exceeds the remaining ${position.remaining.toDecimalString()} " +
                    "(tips ${position.tipTotal.toDecimalString()}, already paid ${position.paidOut.toDecimalString()}) " +
                    "for employee $employeeId in Z-Bon ${zBon.zbonNummer}",
            )
        }
        return position
    }

    /** The employee's position as it stands now — after a committed payout, its new remainder. */
    fun currentStatus(): ZBonDto.EmployeeTipPayoutStatusDto {
        val zBon = sources.zBons.findById(zBonId) ?: error("ZBon $zBonId vanished after its tip payout was booked")
        val position =
            sources.ledger.positionOf(zBon, employeeId)
                ?: error("Employee $employeeId lost their tip position in Z-Bon $zBonId")
        return position.toStatusDto()
    }

    /**
     * Records this payout as a [TipPayoutMethod.BANK_PAYROLL] settlement (F59, option C): the tip was
     * paid by bank transfer or with the payroll, so NO Kassenbuch entry exists — the row is the whole
     * record and only clears the open amount. Re-checks [requirePayable] first; the caller must hold
     * `FiscalLocks.CASH_LEDGER`, the lock every cash payout takes, so a cash payout and a settlement
     * for the same employee cannot both pass on the same remainder.
     *
     * @return the new row's id
     */
    fun recordBankPayrollSettlement(createdBy: UUID): Long {
        requirePayable()
        return sources.payouts.insert(row(kassenbuchHeaderId = null, method = TipPayoutMethod.BANK_PAYROLL, createdBy = createdBy))
    }

    /**
     * The in-transaction half: re-check under the lock, then record the link — so the guard and the
     * booking it guards commit together or not at all.
     */
    fun hook(createdBy: UUID): KassenbuchBookingHook =
        object : KassenbuchBookingHook {
            override fun beforeCreate() {
                requirePayable()
            }

            override fun afterCreate(headerId: Long) {
                sources.payouts.insert(row(kassenbuchHeaderId = headerId, method = TipPayoutMethod.CASH, createdBy = createdBy))
            }
        }

    /** This payout's own row (never a reversal), stamped now. */
    private fun row(
        kassenbuchHeaderId: Long?,
        method: TipPayoutMethod,
        createdBy: UUID,
    ) = NewEmployeeTipPayout(
        zBonId = zBonId,
        employeeId = employeeId,
        kassenbuchHeaderId = kassenbuchHeaderId,
        method = method,
        amount = amount,
        createdBy = createdBy,
        createdAt = currentTimeStamp(),
        reversesPayoutId = null,
    )

    private fun notAvailable(detail: String) = PosException(PosErrorCode.ZBON_TIP_PAYOUT_NOT_AVAILABLE, HttpStatusCode.Conflict, detail)

    companion object {
        /**
         * Fail fast on the request's shape — nothing is read. The amount must be a positive decimal
         * with at most two places (cash is handed out in cents); the employee id a UUID.
         */
        fun parse(
            zBonId: Long,
            request: ZBonDto.CreateTipPayoutRequestDto,
            sources: Sources,
        ): EmployeeTipPayoutBooking =
            EmployeeTipPayoutBooking(
                zBonId = zBonId,
                employeeId = parseEmployeeId(request.employeeId),
                amount = parseAmount(request.amount),
                sources = sources,
            )

        /** The payout's employee id — 400 unless a UUID. Shared with the in-closing payout (F58). */
        fun parseEmployeeId(raw: String): UUID =
            runCatching { UUID.fromString(raw) }.getOrNull()
                ?: throw invalid("employeeId must be a UUID, got '$raw'")

        /**
         * The payout amount — 400 unless a positive decimal with at most two places (cash is handed
         * out in cents). Shared with the in-closing payout (F58), so both paths accept the same input.
         */
        fun parseAmount(raw: String): BigDecimal {
            val amount =
                raw.trim().toBigDecimalOrNull()
                    ?: throw invalid("amount must be a decimal number, got '$raw'")
            if (amount.signum() <= 0) throw invalid("amount must be greater than zero")
            if (amount.stripTrailingZeros().scale() > 2) throw invalid("amount must have at most two decimal places")
            return amount
        }

        private fun invalid(detail: String) = PosException(PosErrorCode.VALIDATION_FAILED, HttpStatusCode.BadRequest, detail)
    }
}
