package org.example.project.features.matching

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.matching.data.repository.MatchCandidateRepositoryImpl
import org.example.project.features.matching.data.service.MatchFactsGatherer
import org.example.project.features.matching.data.service.isEligible
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbBankTransaction
import org.example.project.testutils.seed.accounting.DbInstalment
import org.example.project.testutils.seed.accounting.DbInvoice
import org.example.project.testutils.seed.accounting.DbSupplier
import org.example.project.testutils.seed.accounting.changed
import org.example.project.testutils.seed.accounting.createSupplier
import org.example.project.testutils.seed.accounting.instalment
import org.example.project.testutils.seed.accounting.updateRoleOf
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The gatherer turns one transaction id into the facts and candidates the pure rankers consume.
 *
 * The two supplier resolutions are asserted **separately**, because they answer different questions:
 * an IBAN says who was paid, a recorded SEPA Creditor Identifier says who is collecting under a
 * mandate. Feeding the IBAN's answer to signal 3 would award `EXACT` to evidence that only earns
 * `STRONG`, which is exactly the confident-wrong-answer the ladder exists to prevent.
 */
@Tag("testdb")
@DisplayName("Match facts gatherer")
class MatchFactsGathererTest : AccountingScopeTest() {
    private val gatherer by lazy { MatchFactsGatherer(MatchCandidateRepositoryImpl(repository<DatabaseEngine>()), repository<BankStatementRecordRepository>()) }

    private val ownIban = "DE89370400440532013000"

    private fun setup() {
        seed.manager()
    }

    private fun newSupplier(
        name: String,
        iban: String? = null,
        sepaCreditorId: String? = null,
    ): DbSupplier {
        val repository = repository<SupplierRepository>()
        val created = repository.createSupplier(name = name, vatId = "DE${name.hashCode().toString().take(8)}")
        val supplier = repository.updateRoleOf(created) { it.copy(sepaCreditorId = sepaCreditorId) }
        if (iban != null) repository.registerBankAccount(supplier.partnerId, iban, null, null)
        return supplierEntity(supplier)
    }

    private fun newTransaction(
        amount: BigDecimal,
        counterpartyIban: String? = null,
        counterpartyName: String? = null,
        creditorId: String? = null,
        mandateId: String? = null,
        reversal: Boolean = false,
        resolved: Boolean = true,
        valueDate: LocalDateTime = LocalDateTime(2026, 6, 3, 0, 0),
    ): DbBankTransaction {
        val account =
            fx.bankAccounts.find("iban" to ownIban).firstOrNull()
                ?: fx.bankAccounts.insert {
                    this.shopId = seededShopId
                    this.iban = ownIban
                    bankName = "Sparkasse"
                    createdAt = currentTimeStamp()
                }
        val statement =
            fx.statements.insert {
                accountIban = ownIban
                if (resolved) this.bankAccountId = account.id
                createdAt = currentTimeStamp()
            }
        return fx.transactions.insert {
            this.statementId = statement.id
            bookingDate = valueDate
            this.valueDate = valueDate
            this.amount = amount
            creditDebit = "DEBIT"
            this.counterpartyName = counterpartyName
            this.counterpartyIban = counterpartyIban
            this.creditorId = creditorId
            this.mandateId = mandateId
            reversalIndicator = reversal
        }
    }

    private fun newOpenInvoice(
        supplier: DbSupplier?,
        gross: BigDecimal,
        number: String,
        issued: LocalDateTime = LocalDateTime(2026, 5, 1, 0, 0),
        due: LocalDateTime? = LocalDateTime(2026, 6, 1, 0, 0),
    ): DbInvoice =
        fx.invoices.insert {
            invoiceNumber = number
            this.supplierId = supplier?.id
            taxInclusiveTotal = gross
            openAmount = gross
            issueDate = issued
            dueDate = due
            createdAt = currentTimeStamp()
        }

    private fun newInstalment(
        supplier: DbSupplier?,
        expected: BigDecimal?,
        mandate: String? = null,
        name: String = "Miete Ladenlokal",
        dueDate: LocalDateTime = LocalDateTime(2026, 6, 1, 0, 0),
    ): DbInstalment {
        val contract =
            fx.contracts.insert {
                this.shopId = seededShopId
                this.name = name
                this.supplierId = supplier?.id
                interval = ContractInterval.MONTHLY.name
                dueDay = dueDate.dayOfMonth
                startDate = LocalDateTime(2026, 1, 1, 0, 0)
                expectedAmount = expected
                sepaMandateId = mandate
            }
        return fx.instalments.insert {
            this.contractId = contract.id
            this.dueDate = dueDate
            this.expectedAmount = expected
        }
    }

    @Test
    fun `an unknown transaction id gathers nothing`() {
        setup()
        tx { assertNull(gatherer.gather(999_999L, bookedFrom = null)) }
    }

    @Test
    fun `the counterparty IBAN resolves to its supplier`() {
        setup()
        tx {
            val supplier = newSupplier("Metro AG", iban = "DE02120300000000202051")
            val invoice = newOpenInvoice(supplier, BigDecimal("120.0000"), "RE-2026-0001")
            val id = newTransaction(BigDecimal("120.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertEquals(supplier.id, facts.counterpartySupplierId)
            assertEquals(listOf(invoice.id), facts.invoiceCandidates.map { it.id })
            assertEquals(supplier.id, facts.invoiceCandidates.single().supplierId)
            assertTrue(isEligible(facts.transaction))
        }
    }

    @Test
    fun `an IBAN nobody has recorded resolves to no supplier`() {
        setup()
        tx {
            newSupplier("Metro AG", iban = "DE02120300000000202051")
            val id = newTransaction(BigDecimal("120.0000"), counterpartyIban = "DE99999999999999999999").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertNull(facts.counterpartySupplierId)
        }
    }

    /**
     * The independence proof. The IBAN resolves, the bank quoted a creditor id, and **no** supplier
     * has that identifier recorded — so signal 3's supplier must stay null rather than inheriting
     * the IBAN's answer.
     */
    @Test
    fun `an unrecorded creditor id resolves to no supplier even when the IBAN does`() {
        setup()
        tx {
            val supplier = newSupplier("Metro AG", iban = "DE02120300000000202051", sepaCreditorId = null)
            val id =
                newTransaction(
                    BigDecimal("120.0000"),
                    counterpartyIban = "DE02120300000000202051",
                    creditorId = "DE98ZZZ09999999999",
                ).id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertEquals(supplier.id, facts.counterpartySupplierId)
            assertNull(facts.sepaCreditorSupplierId)
        }
    }

    @Test
    fun `a recorded creditor id resolves to its own supplier`() {
        setup()
        tx {
            val collector = newSupplier("Stadtwerke", sepaCreditorId = "DE98ZZZ09999999999")
            val id = newTransaction(BigDecimal("120.0000"), creditorId = "DE98ZZZ09999999999").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertEquals(collector.id, facts.sepaCreditorSupplierId)
            assertNull(facts.counterpartySupplierId)
        }
    }

    @Test
    fun `a reversal is gathered and then rejected by eligibility`() {
        setup()
        tx {
            val id = newTransaction(BigDecimal("120.0000"), reversal = true).id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertTrue(facts.transaction.reversalIndicator)
            assertFalse(isEligible(facts.transaction))
        }
    }

    @Test
    fun `a statement with no bank account is gathered without one`() {
        setup()
        tx {
            val id = newTransaction(BigDecimal("120.0000"), resolved = false).id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertFalse(facts.transaction.hasBankAccount)
            assertFalse(isEligible(facts.transaction))
        }
    }

    @Test
    fun `an invoice issued before the Buchungsbeginn is not a candidate`() {
        setup()
        tx {
            val supplier = newSupplier("Metro AG", iban = "DE02120300000000202051")
            newOpenInvoice(
                supplier,
                BigDecimal("120.0000"),
                "RE-2025-0001",
                issued = LocalDateTime(2025, 12, 1, 0, 0),
            )
            val kept = newOpenInvoice(supplier, BigDecimal("120.0000"), "RE-2026-0001")
            val id = newTransaction(BigDecimal("120.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = LocalDate(2026, 1, 1)))

            assertEquals(listOf(kept.id), facts.invoiceCandidates.map { it.id })
        }
    }

    @Test
    fun `a settled invoice is not a candidate`() {
        setup()
        tx {
            val supplier = newSupplier("Metro AG", iban = "DE02120300000000202051")
            newOpenInvoice(supplier, BigDecimal("120.0000"), "RE-2026-0002").changed { openAmount = BigDecimal.ZERO }
            val id = newTransaction(BigDecimal("120.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertTrue(facts.invoiceCandidates.isEmpty())
        }
    }

    @Test
    fun `the supplier's normalized name is gathered for the candidates`() {
        setup()
        tx {
            val supplier = newSupplier("Metro Cash & Carry GmbH", iban = "DE02120300000000202051")
            newOpenInvoice(supplier, BigDecimal("120.0000"), "RE-2026-0001")
            val id = newTransaction(BigDecimal("120.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertEquals(supplier.partner.normalizedName, facts.supplierNormalizedNames[supplier.id])
        }
    }

    @Test
    fun `an instalment is gathered with its contract's supplier, mandate and tolerance`() {
        setup()
        tx {
            val supplier = newSupplier("Vermieter", iban = "DE02120300000000202051")
            val instalment = newInstalment(supplier, BigDecimal("1450.0000"), mandate = "MND-4711")
            fx.contracts.update(instalment.contractId) {
                tolerancePct = BigDecimal("5.0000")
                toleranceAbs = BigDecimal("2.0000")
            }
            val id = newTransaction(BigDecimal("1450.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            val candidate = facts.contractCandidates.single()
            assertEquals(instalment.id, candidate.instalmentId)
            assertEquals(supplier.id, candidate.supplierId)
            assertEquals("MND-4711", candidate.sepaMandateId)
            assertEquals(0, BigDecimal("1450.0000").compareTo(candidate.expectedAmount))
            assertEquals(0, BigDecimal("5.0000").compareTo(candidate.tolerancePct))
            assertEquals(0, BigDecimal("2.0000").compareTo(candidate.toleranceAbs))
            assertEquals(LocalDate(2026, 6, 1), candidate.dueDate)
            assertEquals("Miete Ladenlokal", facts.contractNames[candidate.contractId])
        }
    }

    @Test
    fun `a settled instalment and an inactive contract are not candidates`() {
        setup()
        tx {
            val supplier = newSupplier("Vermieter", iban = "DE02120300000000202051")
            newInstalment(supplier, BigDecimal("1450.0000"), name = "Miete").changed {
                openAmount = BigDecimal.ZERO
            }
            newInstalment(supplier, BigDecimal("99.0000"), name = "Alter Vertrag").also {
                fx.contracts.update(it.contractId) { isActive = false }
            }
            val id = newTransaction(BigDecimal("1450.0000"), counterpartyIban = "DE02120300000000202051").id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertTrue(facts.contractCandidates.isEmpty())
        }
    }

    @Test
    fun `the transaction's own fields survive the round trip`() {
        setup()
        tx {
            val tx =
                newTransaction(
                    BigDecimal("120.0000"),
                    counterpartyIban = "DE02120300000000202051",
                    counterpartyName = "METRO Cash Carry",
                    creditorId = "DE98ZZZ09999999999",
                    mandateId = "MND-4711",
                )
            tx.changed {
                remittanceUnstructured = "Rechnung RE-2026-0001"
                remittanceStructuredRef = "RE-2026-0001"
                endToEndId = "E2E-1"
            }

            val facts = requireNotNull(gatherer.gather(tx.id, bookedFrom = null))

            assertEquals(tx.id, facts.transaction.id)
            assertEquals(LocalDate(2026, 6, 3), facts.transaction.valueDate)
            assertEquals(0, BigDecimal("120.0000").compareTo(facts.transaction.amount))
            assertEquals("DEBIT", facts.transaction.creditDebit)
            assertEquals("METRO Cash Carry", facts.transaction.counterpartyName)
            assertEquals("DE02120300000000202051", facts.transaction.counterpartyIban)
            assertEquals("Rechnung RE-2026-0001", facts.transaction.remittanceUnstructured)
            assertEquals("RE-2026-0001", facts.transaction.remittanceStructuredRef)
            assertEquals("E2E-1", facts.transaction.endToEndId)
            assertEquals("MND-4711", facts.transaction.mandateId)
            assertEquals("DE98ZZZ09999999999", facts.transaction.creditorId)
            assertEquals("EUR", facts.currency)
        }
    }

    @Test
    fun `an invoice with no supplier is still a candidate`() {
        setup()
        tx {
            // The fixture's invoice carries no supplier and no due date — still a candidate,
            // because signals 1 and 2 read the reference, not the supplier.
            val loose = alloc.newInvoice(BigDecimal("55.0000"), "RE-2026-0009")
            val id = newTransaction(BigDecimal("55.0000")).id

            val facts = requireNotNull(gatherer.gather(id, bookedFrom = null))

            assertEquals(listOf(loose.id), facts.invoiceCandidates.map { it.id })
            assertNull(facts.invoiceCandidates.single().supplierId)
        }
    }

    /** A debtor whose party is named [name]; returns the debtor id. */
    private fun newDebtor(name: String): Long {
        val shop = seededShopId
        val partner =
            fx.partners
                .insert {
                    this.shopId = shop
                    this.name = name
                    this.normalizedName = name.lowercase()
                    this.createdAt = currentTimeStamp()
                }.id
        return fx.debtors
            .insert {
                this.shopId = shop
                this.partnerId = partner
                this.createdAt = currentTimeStamp()
            }.id
    }

    /** An open ISSUED STANDALONE sales invoice of [debtorId] (null: a one-off guest). */
    private fun newOpenSalesInvoice(
        number: String,
        debtorId: Long?,
    ) {
        fx.salesInvoices.insert {
            this.shopId = seededShopId
            this.invoiceNumber = number
            this.status = SalesInvoiceStatus.ISSUED
            this.revenueOrigin = RevenueOrigin.STANDALONE
            this.debtorId = debtorId
            this.buyerName = "Kunde $number"
            this.issueDate = LocalDateTime(2026, 5, 1, 0, 0)
            this.serviceDate = LocalDateTime(2026, 5, 1, 0, 0)
            this.openAmount = BigDecimal("80.0000")
            this.createdAt = currentTimeStamp()
        }
    }

    @Test
    fun `a debtor whose name normalises to blank is absent from the names, its invoice still a candidate`() {
        setup()
        tx {
            // No letter or digit: the normaliser leaves nothing to compare against.
            val blank = newDebtor("& / -")
            val named = newDebtor("Hotel Sonne GmbH")
            newOpenSalesInvoice("AR-BLANK", blank)
            newOpenSalesInvoice("AR-NAMED", named)
            newOpenSalesInvoice("AR-GUEST", debtorId = null)
            val id = newTransaction(BigDecimal("80.0000")).id

            val facts = gatherer.gather(id, bookedFrom = null)!!

            assertEquals(mapOf(named to "hotel sonne"), facts.debtorNormalizedNames)
            assertEquals(
                listOf("AR-BLANK", "AR-NAMED", "AR-GUEST"),
                facts.salesInvoiceCandidates.map { it.invoiceNumber },
            )
            assertEquals(listOf(blank, named, null), facts.salesInvoiceCandidates.map { it.debtorId })
        }
    }
}
