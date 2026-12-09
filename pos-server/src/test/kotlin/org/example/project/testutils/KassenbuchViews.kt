package org.example.project.testutils

import org.example.project.database.DatabaseFactory
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.CashBookRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.ZBonCloseReaderImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchExportSource
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.payment.data.repository.PaymentTypeRepositoryImpl
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The production [KassenbuchEntryViewLoader] over [engine] (the booted app's engine by default), for tests that build a
 * Kassenbuch service or map an entry by hand: the same six repositories `ReposModule` binds.
 */
fun testKassenbuchEntryViewLoader(engine: DatabaseEngine = DatabaseFactory.engine()): KassenbuchEntryViewLoader =
    KassenbuchEntryViewLoader(
        KassenbuchRecordRepositoryImpl(engine),
        CashBookRecordRepositoryImpl(engine, ::currentTimeStamp),
        ZBonCloseReaderImpl(engine),
        TseTransactionRepositoryImpl(engine),
        EmployeeRepositoryImpl(engine),
        PaymentTypeRepositoryImpl(engine, ::currentTimeStamp),
    )

/** The production [KassenbuchExportSource] of the DATEV Kassenbuch exports over [engine] (the booted app's engine by default). */
fun testKassenbuchExportSource(engine: DatabaseEngine = DatabaseFactory.engine()): KassenbuchExportSource =
    KassenbuchExportSource(
        KassenbuchRecordRepositoryImpl(engine),
        testKassenbuchEntryViewLoader(engine),
        ShopInfoRepositoryImpl(engine),
        DocumentRecordRepositoryImpl(engine, ::currentTimeStamp),
        InvoiceRecordRepositoryImpl(engine, ::currentTimeStamp),
    )

/** Shop [shopId]'s entries created on the days [startDate]..[endDate], as the DATEV Kassenbuch exports select them. */
fun testKassenbuchExportViews(
    shopId: Long,
    startDate: String,
    endDate: String,
    cashBookIds: List<Long>? = null,
): List<KassenbuchEntryView> = testKassenbuchExportSource().viewsOfShop(shopId, startDate, endDate, cashBookIds)
