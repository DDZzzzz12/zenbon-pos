package org.example.project.testutils.seed

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.features.table.domain.models.NewLocationType
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

// Floor and till fixtures on [TestSeed] (step 5 S4c): sessions, order lines, terminals and location types through the
// production repositories; a terminal with a chosen client id through the row builder (no repository takes one).

private val orderItemFixtures = AtomicInteger()

/**
 * Opens a session on the FREE table [tableId] for [owner] (training as [training]) and occupies the table with it, as
 * `RTable.startSession` did; the session id.
 */
fun TestSeed.openSession(
    tableId: Long,
    owner: UUID,
    training: Boolean = false,
): Long =
    write {
        val id = repository<TableSessionRepository>().open(tableId, owner, training)
        check(repository<RTableRepository>().occupy(tableId, id)) { "table $tableId vanished" }
        id
    }

/**
 * `TestData.createOrderItemInSession`: one 5.00 line at VAT `A` in session [sessionId] with [status], on a fresh
 * category and product (`OIS Cat n`, `OIS_Pn`); the line's id. [price] replaces the 5.00 when given.
 */
fun TestSeed.orderItemInSession(
    sessionId: Long,
    status: ItemStatus,
    price: String = "5.00",
): Long {
    val n = orderItemFixtures.incrementAndGet()
    val vat = defaultVatRates().first()
    val category = category("OIS Cat $n")
    val product = product(category.id, "OIS Product $n", "OIS_P$n", "5.0000")
    return orderItem(sessionId, product.id, price, vat, status)
}

/** A non-fiscal-default terminal row as `Terminal.new` left it: device and client id, stamped now, every other column at its default. */
fun TestSeed.terminal(
    deviceId: String,
    clientId: String,
): Long {
    val now = currentTimeStamp()
    return rows.insert("terminals", "device_id" to deviceId, "terminal_id" to clientId, "registered_at" to now, "last_seen_at" to now)
}

/** `TestData.createFiscalRegisteredTerminal`: idempotent per [deviceId]. */
fun TestSeed.fiscalTerminal(
    deviceId: String,
    clientId: String,
) = SeededTippedDay.fiscalTerminal(this, deviceId, clientId)

/** A non-system, non-virtual location type (`LocationTypeRepository.create`); its id. */
fun TestSeed.locationType(
    name: String,
    englishName: String,
    chineseName: String,
    sortOrder: Int = 0,
): Long = write { repository<LocationTypeRepository>().create(NewLocationType(name, englishName, chineseName, false, false, sortOrder)).id }
