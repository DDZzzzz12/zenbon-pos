package org.example.project.features.contract

import kotlinx.datetime.LocalDateTime
import org.example.project.features.contract.domain.models.ContractInstalmentStatus
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbContract
import org.example.project.testutils.seed.accounting.DbSupplier
import org.example.project.testutils.seed.accounting.instalment
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Every assertion reads in its **own** transaction: within one, the former Exposed identity map could serve
 * back the instance just written rather than what the column actually stored, so a column that
 * never persisted would still assert green.
 */
@Tag("testdb")
@DisplayName("contract and contract_instalment")
class ContractTableTest : AccountingScopeTest() {
    @Test
    fun `a contract with a supplier and a tolerance band round-trips`() {
        val supplierId = tx { newSupplier().id }
        val contractId =
            tx {
                newContract(supplier = fx.suppliers.findById(supplierId)) {
                    description = "Gewerbemiete Ladenlokal"
                    expectedAmount = BigDecimal("1250.0000")
                    tolerancePct = BigDecimal("5.0000")
                    toleranceAbs = BigDecimal("20.0000")
                    noticePeriodDays = 90
                    expectsInvoice = true
                    defaultAccountNo = "4210"
                    defaultBuCode = "9"
                    defaultCostCenter = "100"
                }.id
            }

        tx {
            val reloaded = fx.contracts.findById(contractId)!!
            assertEquals("Miete Ladenlokal", reloaded.name)
            assertEquals("Gewerbemiete Ladenlokal", reloaded.description)
            assertEquals(supplierId, reloaded.supplierId)
            assertEquals(0, BigDecimal("1250.0000").compareTo(reloaded.expectedAmount!!))
            assertEquals(0, BigDecimal("5.0000").compareTo(reloaded.tolerancePct!!))
            assertEquals(0, BigDecimal("20.0000").compareTo(reloaded.toleranceAbs!!))
            assertEquals(ContractInterval.MONTHLY.name, reloaded.interval)
            assertEquals(1, reloaded.dueDay)
            assertEquals(90, reloaded.noticePeriodDays)
            assertEquals(true, reloaded.expectsInvoice)
            assertEquals("4210", reloaded.defaultAccountNo)
            assertEquals("9", reloaded.defaultBuCode)
            assertEquals("100", reloaded.defaultCostCenter)
            assertEquals(true, reloaded.isActive)
            assertNull(reloaded.endDate)
            assertNull(reloaded.documentId)
            assertNotNull(reloaded.createdAt, "createdAt must be filled by the column's clientDefault")
        }
    }

    /**
     * The invoice-less kind — rent, a standing order. `expects_invoice` defaults to false and
     * `invoice_id` on its instalments stays null forever; waiting for a document would flag every
     * month as a problem.
     */
    @Test
    fun `an instalment round-trips as OPEN with no invoice`() {
        val contractId = tx { newContract().id }
        val instalmentId =
            tx {
                fx.instalments
                    .insert {
                        this.contractId = fx.contracts.findById(contractId)!!.id
                        dueDate = LocalDateTime(2026, 3, 1, 0, 0)
                        expectedAmount = BigDecimal("1250.0000")
                    }.id
            }

        tx {
            val reloaded = fx.instalments.findById(instalmentId)!!
            assertEquals(contractId, reloaded.contractId)
            assertEquals(LocalDateTime(2026, 3, 1, 0, 0), reloaded.dueDate)
            assertEquals(0, BigDecimal("1250.0000").compareTo(reloaded.expectedAmount!!))
            assertEquals(ContractInstalmentStatus.OPEN.name, reloaded.status)
            assertNull(reloaded.invoiceId, "an invoice-less contract never fills invoice_id")
            assertNull(reloaded.openAmount, "a residual appears only once something is allocated against the instalment")
            assertNotNull(reloaded.createdAt)
        }

        tx {
            assertEquals(false, fx.contracts.findById(contractId)!!.expectsInvoice)
        }
    }

    /**
     * The unique index is what makes the generator idempotent: a second run after a restart must be
     * a no-op rather than a doubled expected outgoing.
     */
    @Test
    fun `the contract_id and due_date pair is unique`() {
        val contractId = tx { newContract().id }
        tx {
            fx.instalments.insert {
                this.contractId = fx.contracts.findById(contractId)!!.id
                dueDate = LocalDateTime(2026, 4, 1, 0, 0)
            }
        }

        assertFailsWith<SQLException> {
            tx {
                fx.instalments.insert {
                    this.contractId = fx.contracts.findById(contractId)!!.id
                    dueDate = LocalDateTime(2026, 4, 1, 0, 0)
                }
            }
        }

        tx {
            assertEquals(1, fx.instalments.all().count(), "the duplicate must not have landed")
        }
    }

    /** The same due date under a *different* contract is not a collision. */
    @Test
    fun `two contracts may share a due date`() {
        val firstId = tx { newContract().id }
        val secondId = tx { newContract(name = "Strom").id }

        tx {
            fx.instalments.insert {
                this.contractId = fx.contracts.findById(firstId)!!.id
                dueDate = LocalDateTime(2026, 4, 1, 0, 0)
            }
            fx.instalments.insert {
                this.contractId = fx.contracts.findById(secondId)!!.id
                dueDate = LocalDateTime(2026, 4, 1, 0, 0)
            }
        }

        tx {
            assertEquals(2, fx.instalments.all().count())
        }
    }

    /**
     * The invoice-bearing kind: the period's invoice arrives, parses, and is tied to the instalment
     * it settles — and `invoice.contract_id` says which contract it arrived under.
     */
    @Test
    fun `an invoice references its contract and an instalment references the invoice`() {
        val contractId = tx { newContract(name = "Telekom").id }
        val invoiceId =
            tx {
                fx.invoices
                    .insert {
                        invoiceNumber = "RE-2026-0042"
                        taxInclusiveTotal = BigDecimal("89.0000")
                        this.contractId = fx.contracts.findById(contractId)?.id
                        createdAt = currentTimeStamp()
                    }.id
            }

        val instalmentId =
            tx {
                fx.instalments
                    .insert {
                        this.contractId = fx.contracts.findById(contractId)!!.id
                        dueDate = LocalDateTime(2026, 5, 1, 0, 0)
                        this.invoiceId = fx.invoices.findById(invoiceId)?.id
                    }.id
            }

        tx {
            val invoice = fx.invoices.findById(invoiceId)!!
            val instalment = fx.instalments.findById(instalmentId)!!
            assertEquals(contractId, invoice.contractId)
            assertEquals(invoiceId, instalment.invoiceId)
        }
    }

    /** `partner_id` is non-null, so the creditor role row needs a party to point at. */
    private fun newSupplier(): DbSupplier =
        fx.suppliers.insert {
            this.partnerId =
                fx.partners
                    .insert {
                        this.shopId = seededShopId
                        name = "Vermietung Meier GmbH"
                        vatId = "DE123456789"
                    }.id
        }

    private fun newContract(
        name: String = "Miete Ladenlokal",
        supplier: DbSupplier? = null,
        configure: DbContract.() -> Unit = {},
    ): DbContract =
        fx.contracts.insert {
            this.shopId = seededShopId
            this.supplierId = supplier?.id
            this.name = name
            interval = ContractInterval.MONTHLY.name
            dueDay = 1
            startDate = LocalDateTime(2026, 1, 1, 0, 0)
            configure()
        }
}
