package org.example.project.core.locks

import org.example.project.db.LockKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class EcrLocksTest {
    @Test
    fun `every allocated key lies in the ecr range and ids are unique`() {
        val keys =
            EcrLocks::class.java.declaredFields
                .filter { it.type == LockKey::class.java }
                .map { field ->
                    field.isAccessible = true
                    field.get(EcrLocks) as LockKey
                }
        assertTrue(EcrLocks.ORDER_NUMBER_SEED in keys && EcrLocks.BILL_NUMBER_SEED in keys, "the reflection must see the allocated keys: $keys")
        keys.forEach { assertTrue(it.id in EcrLocks.FIRST_ID..EcrLocks.LAST_ID, "${it.name} (${it.id}) is outside the ecr range") }
        assertEquals(keys.size, keys.map { it.id }.toSet().size, "duplicate ids in $keys")
    }
}
