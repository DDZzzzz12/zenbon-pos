package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp

// Terminal rows of the S4j tests (step 5, decision D4): the bare `Terminal.new { deviceId; clientId; isActive;
// registeredAt; lastSeenAt }` and `TestData.createFiscalRegisteredTerminal` of the H2 tests. No repository takes a client
// id, so the row builder writes them; every column the entity left unset keeps its table default.

/** An active terminal [deviceId] with client id [clientId], stamped now, nothing else set; its id. */
fun TestSeed.deviceTerminal(
    deviceId: String,
    clientId: String,
): Long {
    val now = currentTimeStamp()
    return rows.insert(
        "terminals",
        "device_id" to deviceId,
        "terminal_id" to clientId,
        "is_active" to true,
        "registered_at" to now,
        "last_seen_at" to now,
    )
}

/** `TestData.createFiscalRegisteredTerminal`: an active fiscal, TSE-registered terminal in [role]; its id. */
fun TestSeed.fiscalRegisteredTerminal(
    deviceId: String,
    clientId: String,
    role: String = "CASHIER",
): Long {
    val now = currentTimeStamp()
    return rows.insert(
        "terminals",
        "device_id" to deviceId,
        "terminal_id" to clientId,
        "role" to role,
        "fiscal" to true,
        "tse_client_registered" to true,
        "is_active" to true,
        "registered_at" to now,
        "last_seen_at" to now,
    )
}
