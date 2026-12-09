package org.example.project.features.tse

import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.tse.data.service.TseVorgangStatusWriter
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [TseVorgangStatusWriter] against recording fakes of the four repositories it writes through. */
class TseVorgangStatusWriterTest {
    /** Every call any fake received, as `<Repository>.<method>(args)`, in order. */
    private val calls = mutableListOf<String>()

    /** What `CancellationRepository.recordSigning` reports as changed. */
    private var batchRows = 0

    private inline fun <reified T : Any> recording(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            when (method.name) {
                "toString" -> T::class.simpleName
                "hashCode" -> 0
                "equals" -> false
                else -> {
                    calls += "${T::class.simpleName}.${method.name}(${args.orEmpty().joinToString()})"
                    answer(method.name)
                }
            }
        } as T

    private val writer =
        TseVorgangStatusWriter(
            bills = recording<BillRepository> { true },
            orders = recording<OrderRepository> { true },
            cancellations = recording<CancellationRepository> { name -> if (name == "recordSigning") batchRows else 1 },
            kassenbuch = recording<KassenbuchRecordRepository> { true },
        )

    @Test
    fun `a batch id signs by batch`() {
        batchRows = 3

        writer.write("b6f1c1d2-batch", TseEntityType.CANCELLATION, TseSigningStatus.SIGNED, tseTransactionId = 41)

        assertEquals(listOf("CancellationRepository.recordSigning(b6f1c1d2-batch, 41, SIGNED)"), calls)
    }

    @Test
    fun `a legacy reference signs its items when the batch matches nothing`() {
        batchRows = 0

        writer.write("12; 13;12", TseEntityType.CANCELLATION, TseSigningStatus.QUEUED)

        assertEquals(
            listOf(
                "CancellationRepository.recordSigning(12; 13;12, null, QUEUED)",
                "CancellationRepository.recordSigningOfLegacyItems([12, 13, 12], null, QUEUED)",
            ),
            calls,
        )
    }

    @Test
    fun `a reference that is neither a batch nor legacy items fails loudly`() {
        batchRows = 0

        val failure =
            assertFailsWith<IllegalStateException> { writer.write("not-a-batch", TseEntityType.CANCELLATION, TseSigningStatus.SIGNED, 41) }

        assertTrue(failure.message!!.contains("not a numeric entity id"))
        assertEquals(listOf("CancellationRepository.recordSigning(not-a-batch, 41, SIGNED)"), calls)
    }

    @Test
    fun `bill, order and Kassenbuch references sign by id`() {
        writer.write("7", TseEntityType.BILL, TseSigningStatus.SIGNED, tseTransactionId = 9)
        writer.write("8", TseEntityType.ORDER, TseSigningStatus.PROCESSING)
        writer.write("10", TseEntityType.KASSENBUCH, TseSigningStatus.FAILED)

        assertEquals(
            listOf(
                "BillRepository.recordSigning(7, 9, SIGNED)",
                "OrderRepository.recordSigning(8, null, PROCESSING)",
                "KassenbuchRecordRepository.recordSigning(10, null, FAILED)",
            ),
            calls,
        )
    }

    @Test
    fun `a non-numeric bill reference fails loudly`() {
        val failure = assertFailsWith<IllegalStateException> { writer.write("B-7", TseEntityType.BILL, TseSigningStatus.SIGNED, 9) }

        assertEquals(
            "referenceId 'B-7' for BILL is not a numeric entity id — signature cannot be linked",
            failure.message,
        )
        assertTrue(failure.cause is NumberFormatException)
        assertEquals(emptyList(), calls)
    }

    @Test
    fun `a missing Vorgang is left alone`() {
        val writerOfNothing =
            TseVorgangStatusWriter(
                bills = recording<BillRepository> { false },
                orders = recording<OrderRepository> { false },
                cancellations = recording<CancellationRepository> { 0 },
                kassenbuch = recording<KassenbuchRecordRepository> { false },
            )

        writerOfNothing.write("7", TseEntityType.BILL, TseSigningStatus.SIGNED, 9)

        assertEquals(listOf("BillRepository.recordSigning(7, 9, SIGNED)"), calls)
    }

    @Test
    fun `VOUCHER writes nothing`() {
        writer.write("V-1", TseEntityType.VOUCHER, TseSigningStatus.SIGNED, 9)

        assertEquals(emptyList(), calls)
    }

    /** The database's failure is the caller's: nothing here catches it. */
    @Test
    fun `a failing repository write propagates`() {
        val failing =
            TseVorgangStatusWriter(
                bills = recording<BillRepository> { throw java.sql.SQLException("connection lost") },
                orders = recording<OrderRepository> { true },
                cancellations = recording<CancellationRepository> { 1 },
                kassenbuch = recording<KassenbuchRecordRepository> { true },
            )

        val failure = runCatching { failing.write("7", TseEntityType.BILL, TseSigningStatus.SIGNED, 9) }.exceptionOrNull()

        assertTrue(generateSequence(failure) { it.cause }.any { it is java.sql.SQLException }, "got $failure")
    }
}
