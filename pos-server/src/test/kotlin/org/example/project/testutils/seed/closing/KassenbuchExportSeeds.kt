package org.example.project.testutils.seed.closing

import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.repository.KassenbuchRecordRepositoryImpl
import org.example.project.features.kassenbuch.data.service.KassenbuchExportEntry
import org.example.project.features.kassenbuch.data.service.KassenbuchExportSource
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.setup.data.repository.ShopInfoRepositoryImpl
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.kassenbuchEntryViewLoader
import org.example.project.utils.formatter.currentTimeStamp

// `testutils/KassenbuchViews.kt` on a TestSeed's engine (step 5 S4h): the DATEV Kassenbuch export source, the views the
// exports select and the export entry of one header, through the same production classes. Each read runs in its own
// read transaction (the H2 helpers ran in the caller's).

private fun TestSeed.engine(): org.example.project.db.DatabaseEngine = repository()

/** The production [KassenbuchExportSource] on this seed's engine (`testKassenbuchExportSource`). */
fun TestSeed.kassenbuchExportSource(): KassenbuchExportSource =
    KassenbuchExportSource(
        KassenbuchRecordRepositoryImpl(engine()),
        kassenbuchEntryViewLoader(),
        ShopInfoRepositoryImpl(engine()),
        DocumentRecordRepositoryImpl(engine(), ::currentTimeStamp),
        InvoiceRecordRepositoryImpl(engine(), ::currentTimeStamp),
    )

/** Header [headerId]'s view as the DATEV mappers take it (`KassenbuchHeader.view()`). */
fun TestSeed.view(headerId: Long): KassenbuchEntryView = read { checkNotNull(kassenbuchEntryViewLoader().load(headerId)) { "no header $headerId" } }

/** Header [headerId]'s DATEV export entry (`KassenbuchHeader.exportEntry()`). */
fun TestSeed.exportEntry(headerId: Long): KassenbuchExportEntry =
    read {
        val view = checkNotNull(kassenbuchEntryViewLoader().load(headerId)) { "no header $headerId" }
        kassenbuchExportSource().entriesOf(listOf(view)).single()
    }

/** Shop [shopId]'s entries created on the days [startDate]..[endDate], as the exports select them (`testKassenbuchExportViews`). */
fun TestSeed.kassenbuchExportViews(
    shopId: Long,
    startDate: String,
    endDate: String,
    cashBookIds: List<Long>? = null,
): List<KassenbuchEntryView> = read { kassenbuchExportSource().viewsOfShop(shopId, startDate, endDate, cashBookIds) }
