package org.example.project.features.tse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.example.project.features.terminal.data.service.TerminalCapabilityResolver
import org.example.project.features.tse.data.provider.local.LocalTseAdminProvider
import org.example.project.features.tse.data.provider.local.LocalTseLifecycleManager
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.fiscal.fiscal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFailsWith

/**
 * Follow-up 8: `LocalTseAdminProvider.runOperation` wrapped every exception that was not a
 * [PosException] as a 500 `TSE_OPERATION_FAILED` with an ERROR log line, a [CancellationException]
 * included, so a dropped request read as a TSE failure. A cancellation now passes through as it is.
 */
@Tag("testdb")
class LocalTseAdminProviderCancellationTest {
    @TempDir
    lateinit var dir: File

    private lateinit var scope: TestDbScope
    private lateinit var provider: LocalTseAdminProvider

    @BeforeEach
    fun open() {
        scope = TestDbScope.open()
        val repository = scope.fiscal.terminalRepository()
        provider =
            LocalTseAdminProvider(
                lifecycleManager = LocalTseLifecycleManager(configSource = { error("not used") }, locate = { null }),
                terminalRepository = repository,
                capabilityResolver = TerminalCapabilityResolver(repository, scope.engine.transactor),
                tx = scope.engine.transactor,
            )
    }

    @AfterEach
    fun close() = scope.close()

    @Test
    fun `an export cancelled while it waits for its own second ends cancelled, not as a TSE failure`() {
        // Early in a wall-clock second, so the second export starts in the same second and waits (RTSE-29).
        while (System.currentTimeMillis() % 1000 > 300) Thread.sleep(5)
        runBlocking {
            // No TSE is attached: the first export fails at once, but it took the export second.
            assertFailsWith<PosException> { provider.exportFull(dir.path) }
            val second = async { provider.exportFull(dir.path) }
            yield() // the second export is now in its same-second wait
            second.cancel()
            assertFailsWith<CancellationException> { second.await() }
        }
    }
}
