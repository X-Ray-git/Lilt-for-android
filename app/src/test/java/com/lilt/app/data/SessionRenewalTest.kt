package com.lilt.app.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class SessionRenewalTest {
    private val device = LoginDevice("a", "u", "1", "q16", "q36", "uid", "sid")
    private val initial = MusicSession("123", "old", 2, 10_000, 1_000, refreshKey = "rk", device = device)
    private val expired = initial.copy(createdAt = 9_000)
    private val fresh = initial.copy(musicKey = "new", expiresIn = 10_000)
    private val saved = mutableListOf<MusicSession>()
    private val forgotten = mutableListOf<MusicSession>()
    private val attempts = mutableListOf<MusicSession>()
    private val events = mutableListOf<Pair<DiagnosticEvent, Int?>>()
    private var asleepSeconds = 0L

    private fun TestScope.machine(
        session: MusicSession = initial,
        register: suspend () -> LoginDevice = { error("Unexpected registration") },
        save: (MusicSession) -> Unit = { saved += it },
        exchange: suspend (MusicSession) -> MusicSession = { fresh },
    ) = SessionRenewal(session,
        // Match the repository's supervisor: a failed async renewal is handled by the retry timer.
        backgroundScope + SupervisorJob(backgroundScope.coroutineContext.job), Any(),
        save = save, forget = { forgotten += it }, register = register,
        exchange = { attempts += it; exchange(it) },
        record = { event, code, _, _ -> events += event to code },
        now = { 10_000L + asleepSeconds + testScheduler.currentTime / 1_000 })

    private fun TestScope.advance(seconds: Long) {
        testScheduler.advanceTimeBy(seconds * 1_000)
        testScheduler.runCurrent()
    }

    private suspend fun failure(action: suspend () -> Unit): MusicApiException = try {
        action()
        error("Expected renewal failure")
    } catch (e: MusicApiException) { e }

    private fun response(code: Any, gateway: Int = 0) = MusicSession.fromLoginResponse(
        JSONObject().put("code", gateway).put("req", JSONObject().put("code", code)), 2)

    @Test fun foregroundAfterDeepSleepRechecksWallTimeWithoutWaitingForOldTimer() = runTest {
        val account = machine()
        account.setOnline(true)
        advance(1)
        asleepSeconds = 920
        account.setOnline(true)
        testScheduler.runCurrent()
        assertEquals(listOf(initial), attempts)
        assertEquals(fresh, account.current)
        advance(100)
        assertEquals(1, attempts.size)
    }

    @Test fun unknownExpiryHasNoTimerAndLongLifetimesRefreshAtMostSixHoursEarly() = runTest {
        assertEquals(10_000 + 7 * 86400L - 21600, initial.copy(expiresIn = 7 * 86400L).renewAt)
        assertEquals(10_000 + 2 * 86400L - 17280, initial.copy(expiresIn = 2 * 86400L).renewAt)
        val account = machine(initial.copy(expiresIn = 0))
        account.setOnline(true)
        advance(10 * 86400)
        assertTrue(attempts.isEmpty())
    }

    @Test fun anInternalTimeoutDoesNotStrandTheNextRetry() = runTest {
        val account = machine(expired) {
            if (attempts.size == 1) withTimeout(200) { delay(2_000) }
            fresh
        }
        account.setOnline(true)
        advance(1)
        assertTrue(forgotten.isEmpty())
        assertEquals(expired, account.current)
        assertEquals(DiagnosticEvent.REFRESH_NETWORK_FAILED, events.last().first)
        advance(60)
        assertEquals(fresh, account.current)
        assertEquals(2, attempts.size)
    }

    @Test fun invalidStatusValuesCannotBeCoercedToARejectionCode() {
        for (code in listOf(1000.1, "1e3", JSONObject.NULL, 4294968296L, "busy", -1)) {
            val error = assertThrows(MusicApiException::class.java) { response(code) }
            assertFalse(error.loginRejected)
        }
        val stale = JSONObject("""{"code":0,"req":{"code":0,"data":{"musicid":"123","musickey":"old","loginType":2,"musickeyCreateTime":1,"keyExpiresIn":100}}}""")
        assertFalse(assertThrows(MusicApiException::class.java) { MusicSession.fromLoginResponse(stale, 2) }.loginRejected)
    }

    @Test fun renewsEarlyOnlyWhileOnlineAndUsesNewKeyForLateRejections() = runTest {
        val account = machine()
        account.setOnline(true)
        advance(899)
        assertTrue(attempts.isEmpty())
        account.setOnline(false)
        advance(2)
        assertEquals(initial, account.active())
        account.setOnline(true)
        testScheduler.runCurrent()
        assertTrue(DiagnosticEvent.REFRESH_EARLY to null in events)
        assertEquals(fresh, account.rejected(initial, 1000))
        assertEquals(listOf(initial), attempts)
        assertEquals(listOf(fresh), saved)
    }

    @Test fun cancelledWaiterDoesNotAbortSharedRenewal() = runTest {
        val reply = CompletableDeferred<MusicSession>()
        val account = machine(expired) { reply.await() }
        val first = async { account.active() }
        val second = async { account.rejected(expired, 1000) }
        testScheduler.runCurrent()
        first.cancel()
        reply.complete(fresh)
        assertEquals(fresh, second.await())
        assertEquals(listOf(expired), attempts)
        assertEquals(listOf(fresh), saved)
    }

    @Test fun lateReplyCannotRestoreSignedOutAccountOrReplaceNewLogin() = runTest {
        val other = initial.copy(musicId = "456")
        for (replacement in listOf(null, other)) {
            val reply = CompletableDeferred<MusicSession>()
            val account = machine(expired) { withContext(NonCancellable) { reply.await() } }
            val request = async { runCatching { account.active() } }
            testScheduler.runCurrent()
            if (replacement == null) account.logout() else account.login(replacement)
            reply.complete(fresh)
            assertTrue(request.await().isFailure)
            assertEquals(replacement, account.current)
            assertEquals(replacement?.profile, account.profile.value)
            failure { account.rejected(expired, 1000) }
        }
        assertEquals(listOf(other), saved)
        assertEquals(listOf(expired), forgotten)
    }

    @Test fun anonymousDeviceRejectionCannotInvalidateAccount() = runTest {
        val legacy = expired.copy(device = null)
        val account = machine(legacy, register = { throw MusicApiException("device", 1000, loginRejected = true) })
        assertFalse(failure { account.active() }.loginRejected)
        assertEquals(legacy, account.current)
        assertTrue(forgotten.isEmpty() && attempts.isEmpty())
        assertTrue(DiagnosticEvent.REFRESH_TEMPORARY_FAILURE to 1000 in events)
        assertFalse(events.any { it.first == DiagnosticEvent.REFRESH_API_FAILED })
    }

    @Test fun renewalDistinguishesApiNetworkAndUnusableResponsesWithoutClearingLogin() = runTest {
        val account = machine(expired) {
            when (attempts.size) {
                1 -> response(10006)
                2 -> throw MusicApiException("test", cause = SocketTimeoutException())
                3 -> MusicSession.fromLoginResponse(MusicParsers.jsonResponse("invalid".toByteArray()), 2)
                4 -> response("invalid")
                else -> fresh
            }
        }
        account.setOnline(true)
        testScheduler.runCurrent()
        assertEquals(DiagnosticEvent.REFRESH_API_FAILED to 10006, events.last())
        assertFalse(failure { account.active() }.loginRejected)
        advance(60)
        assertEquals(DiagnosticEvent.REFRESH_NETWORK_FAILED to null, events.last())
        advance(300)
        assertEquals(DiagnosticEvent.REFRESH_RESPONSE_INVALID to null, events.last())
        advance(900)
        assertEquals(DiagnosticEvent.REFRESH_RESPONSE_INVALID to null, events.last())
        assertEquals(expired, account.current)
        advance(3600)
        assertEquals(fresh, account.current)
        assertTrue(forgotten.isEmpty())
    }

    @Test fun failedLocalCommitIsNotReportedAsNetworkFailure() = runTest {
        val account = machine(expired, save = { throw IOException("test") })
        assertFalse(failure { account.active() }.loginRejected)
        assertTrue(events.any { it.first == DiagnosticEvent.SESSION_SAVE_FAILED })
        assertFalse(events.any { it.first == DiagnosticEvent.REFRESH_NETWORK_FAILED })
        assertEquals(expired, account.current)
    }

    @Test fun temporaryErrorsBackOffAndKeepRegisteredDeviceAcrossRetries() = runTest {
        var registrations = 0
        val account = machine(expired.copy(device = null), register = { registrations++; device }) {
            when (attempts.size) {
                1 -> response(500)
                2 -> response(1000, gateway = 503)
                3 -> response("invalid")
                else -> fresh
            }
        }
        account.setOnline(true)
        testScheduler.runCurrent()
        assertEquals(listOf(expired), saved)
        for ((index, seconds) in listOf(60L, 300L, 900L).withIndex()) {
            advance(seconds - 1)
            assertFalse(failure { account.active() }.loginRejected)
            assertEquals(index + 1, attempts.size)
            assertEquals(expired, account.current)
            advance(1)
        }
        assertEquals(fresh, account.active())
        assertEquals(1, registrations)
        assertEquals(List(4) { expired }, attempts)
        assertTrue(forgotten.isEmpty())
    }

    @Test fun earlyDenialKeepsUsableKeyUntilExpiryAndConfirmedDenial() = runTest {
        val account = machine { response("104401") }
        account.setOnline(true)
        advance(900)
        assertTrue(DiagnosticEvent.REFRESH_DENIED to 104401 in events)
        assertEquals(initial, account.active())
        assertTrue(forgotten.isEmpty())
        advance(100)
        assertEquals(2, attempts.size)
        assertNull(account.current)
        assertNull(account.profile.value)
        assertEquals(listOf(initial), forgotten)
    }

    @Test fun missingRefreshMaterialClearsOnlyExpiredOrRefusedCredentials() = runTest {
        val noKey = initial.copy(refreshKey = "")
        val account = machine(noKey)
        assertEquals(noKey, account.active())
        assertTrue(failure { account.rejected(noKey, 104400) }.loginRejected)
        assertNull(account.current)
        assertNull(machine(expired.copy(refreshKey = "")).current)
        assertEquals(2, forgotten.size)
        assertTrue(attempts.isEmpty())
    }

    @Test fun mismatchedOrStaleReplyNeverOverwritesLocalSession() = runTest {
        for (bad in listOf(fresh.copy(musicId = "456"), fresh.copy(loginType = 1), expired, expired.copy(expiresIn = 0))) {
            val account = machine(expired) { bad }
            assertFalse(failure { account.active() }.loginRejected)
            assertEquals(expired, account.current)
            assertEquals(if (bad.sameAccount(expired)) DiagnosticEvent.REFRESH_RESPONSE_INVALID
                else DiagnosticEvent.REFRESH_ACCOUNT_MISMATCH, events.last().first)
        }
        assertTrue(saved.isEmpty() && forgotten.isEmpty())
    }
}
