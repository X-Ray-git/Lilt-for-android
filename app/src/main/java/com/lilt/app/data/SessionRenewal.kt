package com.lilt.app.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * One login and one renewal in flight for the application. A cancelled lyrics/cover
 * request may stop waiting, but must not interrupt a rotating credential exchange.
 * Only short state changes and durable commits share the logout/cache lock.
 */
internal class SessionRenewal(
    initial: MusicSession?,
    private val scope: CoroutineScope,
    private val lock: Any,
    private val save: (MusicSession) -> Unit,
    private val forget: (MusicSession) -> Unit,
    private val register: suspend () -> LoginDevice,
    private val exchange: suspend (MusicSession) -> MusicSession,
    private val record: (DiagnosticEvent, Int?, Long?, Boolean?) -> Unit,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    @Volatile var current: MusicSession? = initial
        private set
    private val mutableProfile = MutableStateFlow(initial?.profile)
    val profile = mutableProfile.asStateFlow()
    private val expired = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val sessionExpired = expired.asSharedFlow()
    private var online = false
    private var alarm: Job? = null
    private var running: Deferred<MusicSession>? = null
    private var retryAt: Long? = null
    private var retryReason: DiagnosticEvent? = null
    private var failures = 0

    init {
        if (initial != null) {
            logSession(DiagnosticEvent.SESSION_RESTORED, initial)
            if (!initial.validAt(now()) && !initial.canRefresh) clearLocked(DiagnosticEvent.REFRESH_UNAVAILABLE)
        }
    }

    private fun logSession(event: DiagnosticEvent, s: MusicSession) =
        record(event, null, s.expiresIn.takeIf { it > 0 }, s.canRefresh)

    fun setOnline(value: Boolean) = synchronized(lock) {
        online = value
        scheduleLocked()
    }

    /** Called on IO after checking that the QR is still active under the same lock. */
    fun login(s: MusicSession) = synchronized(lock) {
        commitLocked(s)
        resetLocked()
        logSession(if (s.loginType == 2) DiagnosticEvent.QQ_LOGIN else DiagnosticEvent.WECHAT_LOGIN, s)
        scheduleLocked()
    }

    fun updateProfile(expected: MusicSession, updated: MusicSession) = synchronized(lock) {
        if (current === expected && expected != updated) commitLocked(updated)
    }

    fun logout() = synchronized(lock) { clearLocked(DiagnosticEvent.SIGNED_OUT) }

    private fun commitLocked(s: MusicSession) {
        try {
            save(s)
        } catch (e: Exception) {
            record(DiagnosticEvent.SESSION_SAVE_FAILED, null, null, null)
            throw MusicApiException("无法保存登录状态，请稍后重试", cause = e)
        }
        current = s
        mutableProfile.value = s.profile
    }

    private fun resetLocked() {
        alarm?.cancel()
        alarm = null
        running?.cancel()
        running = null
        retryAt = null
        retryReason = null
        failures = 0
    }

    private fun clearLocked(reason: DiagnosticEvent, code: Int? = null) {
        val previous = current ?: return
        resetLocked()
        current = null
        mutableProfile.value = null
        forget(previous)
        record(reason, code, null, null)
        if (reason != DiagnosticEvent.SIGNED_OUT) {
            record(DiagnosticEvent.SESSION_CLEARED, null, null, null)
            expired.tryEmit(EXPIRED)
        }
    }

    suspend fun active(): MusicSession? {
        val s = current ?: return null
        if (s.validAt(now())) return s
        return renew(s, DiagnosticEvent.REFRESH_EXPIRED)
    }

    suspend fun rejected(s: MusicSession, code: Int?) = renew(s, DiagnosticEvent.REFRESH_REJECTED, code)

    private suspend fun renew(s: MusicSession, reason: DiagnosticEvent, code: Int? = null): MusicSession {
        val task = synchronized(lock) {
            val live = current?.takeIf { it.sameAccount(s) } ?: throw MusicApiException("登录状态已变更")
            if (live.musicKey != s.musicKey && live.validAt(now())) return live
            if (!live.canRefresh) {
                clearLocked(DiagnosticEvent.REFRESH_UNAVAILABLE, code)
                throw MusicApiException(EXPIRED, code, loginRejected = true)
            }
            running ?: run {
                // A genuine rejection/expiry can preempt the wait for an early retry.
                if ((retryAt ?: 0) > now() && retryReason != DiagnosticEvent.REFRESH_EARLY) {
                    throw MusicApiException(TEMPORARY)
                }
                startLocked(live, reason, code)
            }
        }
        return task.await()
    }

    /** A single in-process timer. No wake locks, background service or polling. */
    private fun scheduleLocked() {
        alarm?.cancel()
        alarm = null
        val s = current ?: return
        if (!online || !s.canRefresh || running != null) return
        val at = retryAt ?: s.renewAt ?: return
        alarm = scope.launch(start = CoroutineStart.LAZY) {
            delay((at - now()).coerceIn(0L, Long.MAX_VALUE / 1000) * 1000)
            synchronized(lock) {
                if (alarm !== coroutineContext.job) return@synchronized
                alarm = null
                val live = current ?: return@synchronized
                if (now() < at) return@synchronized scheduleLocked()
                val reason = if (!live.validAt(now())) DiagnosticEvent.REFRESH_EXPIRED
                    else retryReason ?: DiagnosticEvent.REFRESH_EARLY
                startLocked(live, reason, null)
            }
        }
        alarm?.start()
    }

    private fun startLocked(s: MusicSession, reason: DiagnosticEvent, code: Int?): Deferred<MusicSession> {
        alarm?.cancel()
        alarm = null
        val task = scope.async(start = CoroutineStart.LAZY) {
            record(reason, code, null, null)
            val job = coroutineContext.job
            var failure = DiagnosticEvent.REFRESH_TEMPORARY_FAILURE
            try {
                val prepared = if (s.device != null) s else {
                    // GetSession is anonymous. Its errors cannot reject this account.
                    val device = try {
                        register()
                    } catch (e: MusicApiException) {
                        record(DiagnosticEvent.DEVICE_SETUP_FAILED, e.serviceCode, null, null)
                        throw MusicApiException(TEMPORARY, e.serviceCode, e)
                    }
                    synchronized(lock) {
                        val live = requireActiveLocked(job)
                        live.copy(device = device).also(::commitLocked)
                    }
                }
                // Only classify exchange failures. Local persistence can also throw an IOException.
                val fresh = try {
                    exchange(prepared)
                } catch (e: Exception) {
                    failure = exchangeFailure(e)
                    throw e
                }
                // An echoed key without lifetime information cannot revive an expired session.
                if (!fresh.sameAccount(prepared) || !fresh.validAt(now()) ||
                    fresh.musicKey == prepared.musicKey && fresh.expiresAt == null) {
                    failure = if (fresh.sameAccount(prepared)) DiagnosticEvent.REFRESH_RESPONSE_INVALID
                        else DiagnosticEvent.REFRESH_ACCOUNT_MISMATCH
                    throw MusicApiException(TEMPORARY)
                }
                synchronized(lock) {
                    requireActiveLocked(job)
                    commitLocked(fresh)
                    running = null
                    failures = 0
                    // Some early responses repeat the existing lifetime. Don't spin.
                    retryAt = fresh.expiresAt?.takeIf { (fresh.renewAt ?: it) <= now() }?.coerceAtMost(now() + 3600)
                    retryReason = retryAt?.let { DiagnosticEvent.REFRESH_EARLY }
                    logSession(DiagnosticEvent.REFRESH_SUCCESS, fresh)
                    scheduleLocked()
                    fresh
                }
            } catch (e: Exception) {
                // An inner operation can time out without cancelling this shared job.
                if (e is CancellationException && !job.isActive) throw e
                synchronized(lock) {
                    val live = requireActiveLocked(job)
                    running = null
                    val error = e as? MusicApiException
                    if (error?.loginRejected == true &&
                        (reason != DiagnosticEvent.REFRESH_EARLY || !live.validAt(now()))) {
                        clearLocked(DiagnosticEvent.REFRESH_DENIED, error.serviceCode)
                        throw MusicApiException(EXPIRED, error.serviceCode, e, loginRejected = true)
                    }
                    val backoff = RETRY_SECONDS[failures.coerceAtMost(RETRY_SECONDS.lastIndex)]
                    failures++
                    retryReason = reason
                    retryAt = if (error?.loginRejected == true) live.expiresAt else now() + backoff
                    record(if (error?.loginRejected == true) DiagnosticEvent.REFRESH_DENIED else failure,
                        error?.serviceCode, null, null)
                    scheduleLocked()
                    throw MusicApiException(TEMPORARY, error?.serviceCode, e)
                }
            }
        }
        running = task
        task.start()
        return task
    }

    private fun exchangeFailure(error: Exception): DiagnosticEvent = when {
        error is MusicApiException && error.serviceCode != null -> DiagnosticEvent.REFRESH_API_FAILED
        error is TimeoutCancellationException || error is IOException && error !is MusicApiException ||
            error.cause is IOException && error.cause !is MusicApiException -> DiagnosticEvent.REFRESH_NETWORK_FAILED
        error is MusicApiException || error is JSONException -> DiagnosticEvent.REFRESH_RESPONSE_INVALID
        else -> DiagnosticEvent.REFRESH_TEMPORARY_FAILURE
    }

    private fun requireActiveLocked(job: Job): MusicSession {
        if (running !== job) throw CancellationException("Login changed")
        return current ?: throw CancellationException("Signed out")
    }

    private companion object {
        const val EXPIRED = "登录已过期，请重新扫码登录"
        const val TEMPORARY = "登录续期暂时失败，将自动重试"
        val RETRY_SECONDS = longArrayOf(60, 300, 900, 3600)
    }
}
