package org.example.project.features.partner

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.debtor.DebtorDto
import org.example.project.db.Transactor
import org.example.project.features.debtor.data.service.DebtorServiceImpl
import org.example.project.features.debtor.domain.repository.DebtorRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The debtor half of [PartnerIdentityWriteTest]: editing a debtor writes the new identity onto the
 * party, not only onto the role's own columns.
 *
 * Reloaded in a separate transaction for the same reason as the creditor test — an assertion made
 * against the in-memory entity would hold even if the write never reached the database.
 */
@Tag("testdb")
@DisplayName("Editing a debtor writes the party")
class DebtorIdentityWriteTest : AccountingScopeTest() {
    private val service by lazy { DebtorServiceImpl(repository<DebtorRepository>(), repository<ShopInfoRepository>(), repository<Transactor>()) }

    @Test
    fun `updating a debtor stores the new identity on its party`() {
        val created =
            runBlocking {
                service.create(DebtorDto.CreateRequestDto(name = "Musterfirma GmbH"))
            }

        runBlocking {
            service.update(
                created.id,
                DebtorDto.UpdateRequestDto(
                    name = "Musterfirma Handels GmbH",
                    legalName = "Musterfirma Handels GmbH",
                    vatId = "DE111222333",
                    city = "Köln",
                ),
            )
        }

        tx {
            val partyId =
                fx.debtors
                    .findById(created.id)!!
                    .partner.id
            val party = fx.partners.findById(partyId)!!
            assertEquals("Musterfirma Handels GmbH", party.name)
            assertEquals("Musterfirma Handels GmbH", party.legalName)
            assertEquals("DE111222333", party.vatId)
            assertEquals("Köln", party.city)
        }
    }
}
