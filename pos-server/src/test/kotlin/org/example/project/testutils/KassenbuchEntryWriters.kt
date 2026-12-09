package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchEntryWriter
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The production [KassenbuchEntryWriter] for tests that build the Kassenbuch repository by hand: the record
 * repositories and the payment types over the engine, on the shop clock, as `ReposModule` wires it.
 */
fun testKassenbuchEntryWriter(): KassenbuchEntryWriter =
    KassenbuchEntryWriter(
        KassenbuchRecordRepositoryImpl(DatabaseFactory.engine()),
        CashBookRecordRepositoryImpl(DatabaseFactory.engine(), ::currentTimeStamp),
        testPaymentTypeRepository(),
        ::currentTimeStamp,
    )
