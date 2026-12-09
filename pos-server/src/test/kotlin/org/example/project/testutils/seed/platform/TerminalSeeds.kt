package org.example.project.testutils.seed.platform

import org.example.project.core.domain.enums.terminal.TerminalRole
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp

// Terminal fixtures on [TestSeed] (step 5 S4g) for rows the old tests built with `Terminal.new`: a till with a chosen
// device and client id, activity, TSE registration and shop. No repository takes a client id, so the row builder writes it.

/** A named fiscal till of [shopId] in [role], stamped now; its id. */
fun TestSeed.till(
    deviceId: String,
    clientId: String,
    name: String,
    shopId: Long?,
    active: Boolean = true,
    tseClientRegistered: Boolean = true,
    role: TerminalRole = TerminalRole.CASHIER,
): Long {
    val now = currentTimeStamp()
    return rows.insert(
        "terminals",
        "device_id" to deviceId,
        "terminal_id" to clientId,
        "name" to name,
        "is_active" to active,
        "fiscal" to true,
        "tse_client_registered" to tseClientRegistered,
        "role" to role.name,
        "shop_info_id" to shopId,
        "registered_at" to now,
        "last_seen_at" to now,
    )
}
