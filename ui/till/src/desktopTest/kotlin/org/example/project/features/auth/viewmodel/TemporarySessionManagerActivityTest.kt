package org.example.project.features.auth.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.example.project.core.auth.PermissionManager
import org.example.project.core.domain.dto.auth.AuthDto
import org.example.project.features.auth.data.remote.TemporarySessionApiClient
import org.example.project.features.auth.presentation.viewmodels.TemporarySessionManager
import org.example.project.testutils.fakes.FakeAuthApiClient
import org.example.project.testutils.fakes.FakeLocalDatabaseManager
import org.example.project.testutils.fakes.FakeTokenStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The dialog promises "automatic extension on activity". A Storno or table transfer happens inside
 * one screen (no navigation), so real interaction must extend the step-up by itself (rt77 N7a) —
 * throttled, so a stream of touches is not a stream of server calls.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemporarySessionManagerActivityTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeTemporarySessionApi(
        var active: AuthDto.TemporarySessionResponseDto?,
    ) : TemporarySessionApiClient {
        var extendFailure: Throwable? = null
        var extendCalls = 0

        override suspend fun createSession(request: AuthDto.TemporarySessionRequestDto): AuthDto.TemporarySessionResponseDto = error("not used")

        override suspend fun getActiveSession(): AuthDto.TemporarySessionResponseDto? = active

        override suspend fun extendSession(sessionId: String): AuthDto.TemporarySessionResponseDto {
            extendCalls++
            extendFailure?.let { throw it }
            return active ?: error("no session")
        }

        override suspend fun endSession(sessionId: String) {
            active = null
        }
    }

    private fun session(
        remainingSeconds: Int = 120,
        expiresAt: String = "2026-09-26T12:10:00Z",
        hardCapAt: String? = "2026-09-26T12:15:00Z",
    ) = AuthDto.TemporarySessionResponseDto(
        sessionId = "SESSION-1",
        managerId = "m-1",
        managerName = "Mia Manager",
        managerRole = "MANAGER",
        deviceId = "POS-1",
        requestingEmployeeId = "e-1",
        expiresAt = expiresAt,
        remainingSeconds = remainingSeconds,
        hardCapAt = hardCapAt,
    )

    private fun manager(api: TemporarySessionApiClient) =
        TemporarySessionManager(
            api,
            PermissionManager(FakeLocalDatabaseManager.create(), FakeTokenStore.create()),
            FakeAuthApiClient(),
        )

    @Test
    fun `user activity extends an active step-up once and is throttled`() {
        val api = FakeTemporarySessionApi(session())
        val vm = manager(api)
        dispatcher.scheduler.runCurrent()

        vm.onUserActivity()
        vm.onUserActivity()
        vm.onUserActivity()
        dispatcher.scheduler.runCurrent()

        assertEquals(1, api.extendCalls)
    }

    @Test
    fun `user activity without an active step-up calls nothing`() {
        val api = FakeTemporarySessionApi(null)
        val vm = manager(api)
        dispatcher.scheduler.runCurrent()

        vm.onUserActivity()
        dispatcher.scheduler.runCurrent()

        assertEquals(0, api.extendCalls)
    }
}
