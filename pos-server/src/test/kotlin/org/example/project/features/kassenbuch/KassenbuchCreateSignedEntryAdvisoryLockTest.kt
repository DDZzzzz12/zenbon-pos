package org.example.project.features.kassenbuch

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.locks.FiscalLocks
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.features.document.domain.service.PdfGenerationService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.data.service.KassenbuchServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingDocuments
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.closing.kassenbuchServiceOf
import org.example.project.testutils.seed.currentBalance
import org.example.project.testutils.seed.firstShop
import org.example.project.testutils.seed.kassenbuchDocuments
import org.example.project.testutils.seed.kassenbuchTseSigner
import org.example.project.testutils.seed.terminal
import org.example.project.testutils.seed.tseVorgangSigner
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Round-7 D9, part 2 — `createSignedEntry` must serialize against `createReport`.
 *
 * The heal-forward sweep (committed separately) removes the *permanent* brick a stranded entry
 * causes, but does not stop the entry being stranded in the first place: an entry committed inside
 * a closing's `REPEATABLE_READ` snapshot is invisible to that closing and lands in the next one
 * (wrong-period attribution) with a transient "open business" window. `createReport` already takes
 * `FiscalLocks.CASH_LEDGER` (advisory id 5000) for its whole transaction; `createSignedEntry` must take the
 * SAME lock so a Kassenbuch booking either commits fully before the closing pins its snapshot or is
 * serialized after it — never in between.
 *
 * This is a **Postgres** test on purpose: the serialization the advisory lock provides can only be observed
 * against a real PostgreSQL. A separate transaction holds lock 5000; the assertion is that
 * `createSignedEntry` cannot make progress while that lock is held, and resumes once it is released.
 *
 * The mutation this guard catches (rule R13): delete the `engine.writeLock.lock(FiscalLocks.CASH_LEDGER)` call
 * from `createSignedEntry` and this test goes RED — the call completes while the lock is held, because
 * it no longer contends for it. The third test pins the renumbering: the retired id 1 no longer blocks it.
 */
@Tag("testdb")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("KassenbuchServiceImpl.createSignedEntry serializes on FiscalLocks.CASH_LEDGER (R7-D9)")
class KassenbuchCreateSignedEntryAdvisoryLockTest {
    private val DEV = "test-device"
    private val ADVISORY_LOCK_KEY = FiscalLocks.CASH_LEDGER.id

    private lateinit var db: TestDbScope
    private lateinit var service: KassenbuchServiceImpl
    private lateinit var employee: EmployeeRecord
    private lateinit var emp: String

    @BeforeAll
    fun startDatabase() {
        db = TestDbScope.open()

        val tseFactory =
            org.example.project.features.tse.domain.factory.TseServiceFactory(
                tseSignClient = noopProxy(),
                signer = db.seed.tseVorgangSigner(noopProxy(), noopProxy(), noopProxy()),
            )
        service =
            db.seed.kassenbuchServiceOf(
                terminalRepository = db.seed.repository(),
                documents =
                    db.seed.kassenbuchDocuments(
                        pdfGenerationService = fakePdfGenerationService,
                        documentManagementService = fakeDocumentManagementService,
                    ),
                configManager = disabledTseConfigManager,
                signer = db.seed.kassenbuchTseSigner(disabledTseConfigManager, tseFactory, noopProxy()),
            )

        db.seed.shop()
        employee = db.seed.admin()
        emp = employee.id.toString()
        run {
            db.fiscalRows.terminal(
                deviceId = DEV,
                clientId = "client-1",
                terminalBrand = "TestBrand",
                terminalModel = "TestModel",
                terminalSerialNr = "SN-1",
                terminalSwBrand = "SwBrand",
                terminalSwVersion = "1.0",
                isActive = true,
                tseClientRegistered = true,
                registeredAt = currentTimeStamp(),
                lastSeenAt = currentTimeStamp(),
            )
        }
    }

    @AfterAll
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `createSignedEntry cannot proceed while a concurrent transaction holds the cash-ledger lock`() =
        runBlocking {
            // F59: the Kassenminus guard refuses an outflow from an unfunded till, so the probe's
            // 50.00 expense needs 50.00 in the Ladenkasse first. A deposit, booked before the lock is
            // taken; it does not touch what this test asserts (the probe's own belegtext).
            service.createEntry(emp, DEV, entry(KassenbuchEntryType.CASH_DEPOSIT, "50.00", cashBookId = null, belegtext = "Wechselgeld"))
            val docId = newDocumentId("wareneinkauf.pdf")
            val request =
                KassenbuchDto.CreateKassenbuchEntryRequestDto(
                    entryType = KassenbuchEntryType.CASH_EXPENSE,
                    lines =
                        listOf(
                            KassenbuchDto.EntryLineDto(vatRate = "19", amount = "50.0", belegtext = "Waren"),
                        ),
                    belegtext = UNIQUE_BELEGTEXT,
                    documentId = docId,
                )

            // A concurrent transaction holds the cash-ledger lock (5000) — exactly what createReport holds
            // for the whole of its closing transaction.
            val sideConn = db.db.dataSource.connection
            sideConn.autoCommit = false
            sideConn
                .prepareStatement("SELECT pg_advisory_xact_lock($ADVISORY_LOCK_KEY)")
                .executeQuery()
                .use { it.next() }

            try {
                val call = async(Dispatchers.IO) { service.createEntry(emp, DEV, request) }

                // While the lock is held, createSignedEntry must block on its first statement.
                delay(2_000)
                assertFalse(
                    call.isCompleted,
                    "createSignedEntry completed while the cash-ledger lock (5000) was held by a concurrent " +
                        "transaction — it is NOT serializing against createReport (R7-D9). Take " +
                        "`engine.writeLock.lock(FiscalLocks.CASH_LEDGER)` as its first statement.",
                )

                // Releasing the lock must let it finish — proving it was blocked ONLY on the lock.
                sideConn.commit()
                withTimeout(10_000) { call.await() }
                assertTrue(call.isCompleted, "createSignedEntry did not resume after the lock was released")
            } finally {
                if (!sideConn.isClosed) sideConn.close()
            }

            // The entry was created exactly once (not lost, not duplicated by the wait).
            run {
                assertEquals(
                    1L,
                    db.sql.long("SELECT count(*) FROM kassenbuch_header WHERE belegtext = ?", UNIQUE_BELEGTEXT),
                    "the entry must be created exactly once after the lock is released",
                )
            }
        }

    /**
     * F59 — the Kassenminus guard reads the balance UNDER the cash-ledger lock, so two withdrawals racing
     * for the same cash serialize and the second sees the first. Both calls are started while a side
     * transaction holds the lock, so both are queued at their first statement and contend for real;
     * releasing it lets them run one after the other. Without the lock (or with the guard read before
     * it) both would read 10.00 and both would pass, leaving the Tresor at −2.00.
     */
    @Test
    fun `two withdrawals racing for the same cash cannot both pass the Kassenminus guard`() =
        runBlocking {
            val tresor =
                run {
                    db.seed
                        .cashBook(
                            db.seed.firstShop().shopId,
                            "Race-Tresor",
                            false,
                            "1010",
                        ).id
                }
            service.createEntry(emp, DEV, entry(KassenbuchEntryType.CASH_DEPOSIT, "10.00", tresor, "Einlage"))

            val sideConn = db.db.dataSource.connection
            sideConn.autoCommit = false
            sideConn
                .prepareStatement("SELECT pg_advisory_xact_lock($ADVISORY_LOCK_KEY)")
                .executeQuery()
                .use { it.next() }
            val outcomes =
                try {
                    val first =
                        async(
                            Dispatchers.IO,
                        ) { runCatching { service.createEntry(emp, DEV, entry(KassenbuchEntryType.CASH_EXPENSE, "6.00", tresor, "Race A")) } }
                    val second =
                        async(
                            Dispatchers.IO,
                        ) { runCatching { service.createEntry(emp, DEV, entry(KassenbuchEntryType.CASH_EXPENSE, "6.00", tresor, "Race B")) } }
                    delay(1_000)
                    assertFalse(first.isCompleted || second.isCompleted, "both must be queued on the lock")
                    sideConn.commit()
                    withTimeout(15_000) { listOf(first.await(), second.await()) }
                } finally {
                    if (!sideConn.isClosed) sideConn.close()
                }

            assertEquals(1, outcomes.count { it.isSuccess }, "exactly one withdrawal fits: $outcomes")
            val refusal = outcomes.single { it.isFailure }.exceptionOrNull()
            assertTrue(
                refusal is org.example.project.infrastructure.errors.PosException &&
                    refusal.code == org.example.project.core.error.PosErrorCode.KASSENBUCH_INSUFFICIENT_CASH,
                "the other is the Kassenminus refusal, not some other error: $refusal",
            )
            run {
                val balance =
                    db.seed.currentBalance(
                        db.seed.firstShop().shopId,
                        tresor,
                    )
                assertEquals(0, java.math.BigDecimal("4.00").compareTo(balance), "10.00 − 6.00, never −2.00")
            }
        }

    /**
     * The renumbering (lock 1 → `FiscalLocks.CASH_LEDGER`, 5000): a transaction holding the retired id 1 is no
     * longer the cash-ledger lock, so `createSignedEntry` completes while it is held. Goes RED if any site
     * still takes id 1.
     */
    @Test
    fun `holding the retired lock 1 no longer blocks createSignedEntry`() =
        runBlocking {
            val sideConn = db.db.dataSource.connection
            sideConn.autoCommit = false
            sideConn
                .prepareStatement("SELECT pg_advisory_xact_lock($RETIRED_LOCK_ID)")
                .executeQuery()
                .use { it.next() }
            try {
                // On its own dispatcher: a call still blocked on id 1 cannot be cancelled by the timeout, so the
                // side connection must be released (finally) before the blocked call can end and the test fail.
                val call =
                    async(Dispatchers.IO) {
                        service.createEntry(emp, DEV, entry(KassenbuchEntryType.CASH_DEPOSIT, "5.00", cashBookId = null, belegtext = RETIRED_LOCK_BELEGTEXT))
                    }
                assertNotNull(
                    withTimeoutOrNull(10_000) { call.await() },
                    "createSignedEntry is still blocked on the retired advisory id 1: a site still takes it",
                )
            } finally {
                sideConn.rollback()
                sideConn.close()
            }
            run {
                assertEquals(
                    1L,
                    db.sql.long("SELECT count(*) FROM kassenbuch_header WHERE belegtext = ?", RETIRED_LOCK_BELEGTEXT),
                    "the entry was booked while id 1 was held",
                )
            }
        }

    private fun entry(
        type: KassenbuchEntryType,
        amount: String,
        cashBookId: Long?,
        belegtext: String,
    ) = KassenbuchDto.CreateKassenbuchEntryRequestDto(
        entryType = type,
        lines = listOf(KassenbuchDto.EntryLineDto(vatRate = "19", amount = amount)),
        belegtext = belegtext,
        documentId = newDocumentId("$belegtext.pdf"),
        cashBookId = cashBookId,
    )

    // ---------------------------------------------------------------- fixtures / fakes

    private companion object {
        const val UNIQUE_BELEGTEXT = "R7D9-ADVISORY-LOCK-PROBE"
        const val RETIRED_LOCK_BELEGTEXT = "RETIRED-LOCK-1-PROBE"
        const val RETIRED_LOCK_ID = 1L
    }

    private var docCounter = 0

    private fun newDocumentId(filename: String): Long =
        run {
            ClosingDocuments(db.seed)
                .create(
                    filename = filename,
                    fileType = "INVOICE",
                    filePath = "/tmp/test/${++docCounter}-$filename",
                    fileSize = 1024L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = employee.id,
                    contentHash = "hash-$docCounter-$filename",
                    mediaType = "application/pdf",
                ).id
        }

    /** Throwing proxy for collaborators that must NOT be reached in DISABLED-TSE mode. */
    private inline fun <reified T : Any> noopProxy(): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(
            T::class.java.classLoader,
            arrayOf(T::class.java),
        ) { _, method, _ ->
            throw NotImplementedError("Stub: ${T::class.simpleName}.${method.name} should not be called")
        } as T
    }

    private val disabledTseConfigManager: org.example.project.core.config.IShopConfigurationManager by lazy {
        Proxy.newProxyInstance(
            org.example.project.core.config.IShopConfigurationManager::class.java.classLoader,
            arrayOf(org.example.project.core.config.IShopConfigurationManager::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getTseMode" -> org.example.project.core.domain.enums.setup.TseMode.DISABLED
                "getTseConfig" ->
                    org.example.project.core.domain.dto.tse.TseConfigDto.TseConfig(
                        timeAdminPin = "00000",
                    )
                // createSignedEntry checks the Beleg-age limit (e1240a3c2); the unset default is what
                // a shop without the setting gets. A proxied suspend fun returns its value directly.
                "getKassenbuchMaxBelegAgeDays" ->
                    org.example.project.core.utils.KassenbuchBelegDateRule
                        .effectiveMaxAgeDays(null)
                else -> throw NotImplementedError(
                    "Stub: IShopConfigurationManager.${method.name} should not be called",
                )
            }
        } as org.example.project.core.config.IShopConfigurationManager
    }

    private val fakePdfGenerationService: PdfGenerationService by lazy {
        Proxy.newProxyInstance(
            PdfGenerationService::class.java.classLoader,
            arrayOf(PdfGenerationService::class.java),
        ) { _, method, _ ->
            throw NotImplementedError("PdfGenerationService.${method.name} should not be called")
        } as PdfGenerationService
    }

    private val fakeDocumentManagementService: DocumentManagementService by lazy {
        Proxy.newProxyInstance(
            DocumentManagementService::class.java.classLoader,
            arrayOf(DocumentManagementService::class.java),
        ) { _, method, _ ->
            if (method.name == "copyDocument") {
                newDocumentId("copied-doc.pdf")
            } else {
                throw NotImplementedError("DocumentManagementService.${method.name} should not be called")
            }
        } as DocumentManagementService
    }
}
