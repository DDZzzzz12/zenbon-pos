package org.example.project.features.bill

import org.example.project.features.bill.data.service.BillServiceImpl
import org.koin.core.context.GlobalContext

/**
 * The real [BillServiceImpl] built by reflection over its one constructor, so the tests do not pin its parameter
 * list. A parameter whose type is a key of [overrides] takes that value; the bill's signer (`BillSigner`) is built
 * the same way over the same arguments, so a stood-in sale signing reaches it too; every other parameter comes from
 * [resolve] (by default Koin).
 */
object BillServiceRig {
    private const val SIGNER = "org.example.project.features.bill.data.service.BillSigner"

    fun billService(
        overrides: Map<Class<*>, Any> = emptyMap(),
        resolve: (Class<*>) -> Any = { type -> GlobalContext.get().get<Any>(type.kotlin) },
    ): BillServiceImpl = build(BillServiceImpl::class.java, overrides, resolve) as BillServiceImpl

    private fun build(
        type: Class<*>,
        overrides: Map<Class<*>, Any>,
        resolve: (Class<*>) -> Any,
    ): Any {
        val constructor = type.constructors.single()
        val arguments =
            constructor.parameterTypes.map { parameter ->
                overrides[parameter] ?: if (parameter.name == SIGNER) build(parameter, overrides, resolve) else resolve(parameter)
            }
        return constructor.newInstance(*arguments.toTypedArray())
    }
}
