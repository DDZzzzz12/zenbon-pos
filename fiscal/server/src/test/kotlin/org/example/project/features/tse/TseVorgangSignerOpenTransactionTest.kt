package org.example.project.features.tse

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Isolation
import org.example.project.db.Transactor
import org.example.project.features.audit.domain.service.TransactionAuditService
import org.example.project.features.tse.data.service.TseSignRequest
import org.example.project.features.tse.data.service.TseVorgangSigner
import org.example.project.features.tse.domain.provider.TseSignProvider
import org.example.project.features.tse.domain.repository.TseExplanationRepository
import org.example.project.features.tse.domain.repository.TseTransactionRepository
import org.example.project.infrastructure.errors.PosException
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The signer refuses to run while the caller holds a database transaction (E2E R2-7), and it learns that from its
 * [Transactor.isInTransaction], on every engine. The refusal comes before any read, write or device call.
 */
class TseVorgangSignerOpenTransactionTest {
    private val untouchedCalls = mutableListOf<String>()

    /** A transactor whose caller already holds a transaction; running a block through it is a failure. */
    private object InsideTransaction : Transactor {
        override suspend fun <T> run(
            write: Boolean,
            isolation: Isolation,
            block: () -> T,
        ): T = throw AssertionError("the signer opened a transaction while one was open")

        override suspend fun <T> runIndependent(block: () -> T): T = throw AssertionError("the signer wrote while a transaction was open")

        override fun isInTransaction(): Boolean = true
    }

    private inline fun <reified T> untouched(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "Untouched"
                "hashCode" -> 0
                "equals" -> false
                else -> {
                    untouchedCalls += "${T::class.java.simpleName}.${method.name}"
                    throw AssertionError("unexpected call ${T::class.java.simpleName}.${method.name}")
                }
            }
        } as T

    @Test
    fun `signing while the transactor reports an open transaction is a TSE signing failure and touches nothing`() {
        val signer =
            TseVorgangSigner(
                untouched<TseSignProvider>(),
                untouched<TseTransactionRepository>(),
                untouched<TransactionAuditService>(),
                untouched<TseExplanationRepository>(),
                InsideTransaction,
            )
        val request = TseSignRequest("42", TseEntityType.BILL, "Kassenbeleg-V1", "Beleg^1.00_0.00_0.00_0.00_0.00^1.00:Bar", "TER-001")

        val failure = assertFailsWith<PosException> { runBlocking { signer.sign(request) } }

        assertEquals(PosErrorCode.TSE_SIGNING_FAILED, failure.code)
        assertEquals(HttpStatusCode.ServiceUnavailable, failure.httpStatus)
        assertEquals(emptyList(), untouchedCalls)
    }
}
