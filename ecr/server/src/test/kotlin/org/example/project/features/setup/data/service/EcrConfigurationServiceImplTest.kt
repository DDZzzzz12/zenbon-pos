package org.example.project.features.setup.data.service

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.setup.data.repository.ConfigurationRepository
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals

/** Pins the order of effects of the save functions: commit, then cache refresh, then (order rules) publish. */
class EcrConfigurationServiceImplTest {
    private val events = mutableListOf<String>()

    private val tx =
        object : Transactor {
            override suspend fun <T> run(
                write: Boolean,
                isolation: Isolation,
                block: () -> T,
            ): T {
                events += "begin"
                return block().also { events += "commit" }
            }

            override suspend fun <T> runIndependent(block: () -> T): T = block()

            override fun isInTransaction(): Boolean = false
        }

    private val repository =
        proxy<ConfigurationRepository> { name, args ->
            events += "$name:${args?.getOrNull(1)}"
            null
        }

    private val manager =
        proxy<IShopConfigurationManager> { name, _ ->
            events += name
            true
        }

    private val service = EcrConfigurationServiceImpl(repository, tx, manager) { events += "publish" }

    @Test
    fun `saveOrderRules commits, then refreshes, then publishes`() =
        runTest {
            service.saveOrderRules(1L, JsonPrimitive(true))

            assertEquals(
                listOf("begin", "setSetting:ORDER_RULES", "commit", "refreshConfiguration", "publish"),
                events,
            )
        }

    @Test
    fun `saveBillingRules commits then refreshes and publishes nothing`() =
        runTest {
            service.saveBillingRules(1L, JsonPrimitive(true))

            assertEquals(listOf("begin", "setSetting:BILLING_RULES", "commit", "refreshConfiguration"), events)
        }

    private inline fun <reified T : Any> proxy(crossinline handler: (String, Array<Any?>?) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            handler(method.name, args)
        } as T
}
