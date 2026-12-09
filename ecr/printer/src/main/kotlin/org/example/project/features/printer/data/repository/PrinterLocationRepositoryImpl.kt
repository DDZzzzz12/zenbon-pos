package org.example.project.features.printer.data.repository

import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.Language
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.ecr.db.PrinterQueries
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterLocationRecord
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterLocationRepository

/**
 * [PrinterLocationRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of queries (`Printer.sq`). Never opens a transaction; the calling service owns it.
 *
 * Category ids that name no product category are dropped before the links are written, so a stale id in a request
 * is ignored rather than a foreign-key error.
 */
class PrinterLocationRepositoryImpl(
    private val engine: DatabaseEngine,
) : PrinterLocationRepository {
    private val queries: PrinterQueries = EcrDatabases.create(engine.driver).printerQueries

    override fun create(change: PrinterLocationChange): PrinterLocationRecord {
        val setup = change.setup
        queries.insertSetup(
            printer_type = setup.printerType.name,
            printer_name = setup.printerName,
            printer_ip = setup.printerIp,
            printer_port = setup.printerPort?.toLong(),
            default_printer = setup.defaultPrinter,
            ipp_document_format = setup.ippDocumentFormat?.name,
        )
        val setupId = engine.sql.lastInsertId()
        queries.insertLocation(
            printer_location = change.printerLocation,
            print_bill = change.printBill,
            is_active = true,
            language = change.language.name,
            beep_mode = change.beepMode.name,
            printer_setup_id = setupId,
        )
        val locationId = engine.sql.lastInsertId()
        linkCategories(locationId, change.categoryIds)
        return checkNotNull(findById(locationId)) { "Printer location $locationId vanished after its insert" }
    }

    override fun findById(id: Long): PrinterLocationRecord? = queries.selectLocationById(id, ::toRecord).executeAsOneOrNull()

    override fun findBySetupId(setupId: Long): PrinterLocationRecord? = queries.selectLocationBySetupId(setupId, ::toRecord).executeAsOneOrNull()

    override fun list(includeInactive: Boolean): List<PrinterLocationRecord> =
        if (includeInactive) {
            queries.selectLocations(::toRecord).executeAsList()
        } else {
            queries.selectActiveLocations(::toRecord).executeAsList()
        }

    override fun update(
        id: Long,
        change: PrinterLocationChange,
    ): PrinterLocationRecord? {
        val existing = findById(id) ?: return null
        writeSetup(existing.setup.id, change.setup)
        queries.updateLocation(
            printerLocation = change.printerLocation,
            printBill = change.printBill,
            language = change.language.name,
            beepMode = change.beepMode.name,
            id = id,
        )
        queries.deleteCategoryLinks(id)
        linkCategories(id, change.categoryIds)
        return findById(id)
    }

    override fun setActive(
        id: Long,
        active: Boolean,
    ): Boolean = queries.updateActive(active = active, id = id).value > 0

    override fun nameExists(
        name: String,
        excludeId: Long?,
    ): Boolean =
        if (excludeId == null) {
            queries.selectIdByName(name).executeAsList().isNotEmpty()
        } else {
            queries.selectIdByNameExcluding(name = name, excludeId = excludeId).executeAsList().isNotEmpty()
        }

    override fun locationsByCategoryIds(categoryIds: Collection<Int>): Map<Int, List<PrinterLocationRecord>> {
        if (categoryIds.isEmpty()) return emptyMap()
        val links = queries.selectLinksByCategoryIds(categoryIds.map { it.toLong() }.distinct()).executeAsList()
        val locations = links.map { it.printer_location_id }.distinct().associateWith { checkNotNull(findById(it)) }
        return links
            .groupBy({ it.product_category_id.toInt() }, { checkNotNull(locations[it.printer_location_id]) })
    }

    private fun writeSetup(
        setupId: Long,
        setup: PrinterSetupChange,
    ) {
        queries.updateSetup(
            printerType = setup.printerType.name,
            printerName = setup.printerName,
            printerIp = setup.printerIp,
            printerPort = setup.printerPort?.toLong(),
            defaultPrinter = setup.defaultPrinter,
            ippDocumentFormat = setup.ippDocumentFormat?.name,
            id = setupId,
        )
    }

    private fun linkCategories(
        locationId: Long,
        categoryIds: List<Long>,
    ) {
        if (categoryIds.isEmpty()) return
        val existing = queries.selectExistingCategoryIds(categoryIds).executeAsList().toSet()
        categoryIds
            .distinct()
            .filter { it in existing }
            .sorted()
            .forEach { queries.insertCategoryLink(it, locationId) }
    }

    private fun toRecord(
        id: Long,
        printerLocation: String,
        printBill: Boolean,
        isActive: Boolean,
        language: String,
        beepMode: String,
        printerSetupId: Long,
    ): PrinterLocationRecord {
        val setup = checkNotNull(queries.selectSetupById(printerSetupId).executeAsOneOrNull()) { "Printer setup $printerSetupId is missing" }
        return PrinterLocationRecord(
            id = id,
            printerLocation = printerLocation,
            printBill = printBill,
            isActive = isActive,
            language = Language.valueOf(language),
            beepMode = BeepMode.valueOf(beepMode),
            setup = setup.toRecord(),
            categoryIds = queries.selectCategoryIdsOfLocation(id).executeAsList(),
        )
    }
}
