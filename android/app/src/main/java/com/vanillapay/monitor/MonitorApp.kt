package com.vanillapay.monitor

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.vanillapay.monitor.parse.Channel
import com.vanillapay.monitor.parse.PaymentNotice
import com.vanillapay.monitor.parse.isDiagnostic
import com.vanillapay.monitor.parse.parseReceipt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel as Signal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class MonitorState(
    val loaded: Boolean = false,
    val session: Credential? = null,
    val banned: Boolean = false,
    internal val binding: Any = Any(),
) {
    internal val activeBinding get() = binding.takeIf { loaded && session?.started == true }
}

class MonitorApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val api = DeviceApi()
    internal val connectionDiagnostics by lazy { MonitorDiagnostics(scope, { noBackupFilesDir }) }
    private val diagnosticLogFiles by lazy { DiagnosticLogFiles(this) }
    internal val diagnosticLogActions by lazy { DiagnosticLogActions(connectionDiagnostics, diagnosticLogFiles, scope) }
    val database by lazy { Room.databaseBuilder(this, MonitorDatabase::class.java, "monitor.db").build() }
    private val vault by lazy { CredentialVault(this) }
    private val bootCount by lazy {
        runCatching { Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) }
            .getOrDefault(-1).takeIf { it >= 0 }
    }
    private val sessionLock = Mutex()
    private val mutableState = MutableStateFlow(MonitorState())
    val state = mutableState.asStateFlow()
    val uploads = Signal<Unit>(Signal.CONFLATED)
    private val mutableHeartbeat = MutableStateFlow(HeartbeatRuntime())
    internal val heartbeat = mutableHeartbeat.asStateFlow()
    private val heartbeatCommits = Signal<Unit>(Signal.CONFLATED)
    // Session, owner and listener changes share the linearization point with Call.enqueue.
    private val submissionLock = Any()
    private var activeBinding: Any? = null
    @Volatile private var heartbeatOwner: MonitorHeartbeat? = null
    private var rejected = false
    private var lastHeartbeatStart: Long? = null
    private var scheduledInterval = 30
    private var pendingHeartbeat: HeartbeatCommit? = null
    private var calibration: ClockCalibration? = null // sessionLock
    private var persistedCalibration: ClockCalibration? = null // sessionLock
    private var bindingInterval = 30 // sessionLock
    internal val listener = MonitorListenerConnection(submissionLock, { notificationAccess(this) }) { event ->
        connectionDiagnostics.record(event)
        wakeHeartbeat(if (event == DiagnosticEvent.PERMISSION_RESTORED) HeartbeatTrigger.PERMISSION_RECOVERY
            else HeartbeatTrigger.LISTENER_RECOVERY)
    }
    private val rebind = ListenerRebind()
    private var lastDeliverySample: Long? = null

    override fun onCreate() {
        super.onCreate()
        connectionDiagnostics.prune()
        scope.launch(Dispatchers.IO) { runCatching { diagnosticLogFiles.prune() } }
        scope.launch {
            restoreCredential(withContext(Dispatchers.IO) { vault.load() })
        }
        startHeartbeatWriter()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork("monitor-history-retention", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<RetentionWorker>(1, TimeUnit.DAYS).build())
    }

    private fun startHeartbeatWriter() {
        scope.launch {
            for (ignored in heartbeatCommits) {
                try {
                    applyLatestHeartbeat()
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    connectionDiagnostics.record(DiagnosticEvent.HEARTBEAT_PERSIST_FAILED)
                }
            }
        }
    }

    suspend fun bind(base: String, code: String, name: String) = sessionLock.withLock {
        check(state.first { it.loaded }.session == null)
        val before = ClockAnchor.now()
        val session = api.bind(base, code, name)
        val after = ClockAnchor.now()
        val measured = ClockCalibration(session.offsetMillis, after).takeIf { before.sameClock(after) }
        val saved = withContext(Dispatchers.IO) {
            measured?.takeIf { it.anchor.sameClock(ClockAnchor.now()) }.also { vault.save(session, it, bootCount) }
        }
        publishState(MonitorState(loaded = true, session = session.copy(offsetMillis = 0)), saved, saved)
        pruneLocked()
    }

    suspend fun startMonitoring() = sessionLock.withLock {
        val session = mutableState.value.session ?: return@withLock
        if (!session.started) {
            val started = session.copy(started = true)
            persistedCalibration = withContext(Dispatchers.IO) {
                calibration?.takeIf { it.anchor.sameClock(ClockAnchor.now()) }.also { vault.save(started, it, bootCount) }
            }
            publishState(state.value.copy(session = started))
        }
        launchService()
    }

    private fun restoreCredential(stored: StoredCredential?) {
        val restored = stored?.restoreCalibration(ClockAnchor.now(), bootCount)
        publishState(MonitorState(loaded = true, session = stored?.session?.copy(offsetMillis = 0)),
            restored, restored.takeIf { stored?.calibration != null })
    }

    private fun publishState(next: MonitorState) = publishState(next, null, null)

    private fun publishState(next: MonitorState, restored: ClockCalibration?, saved: ClockCalibration?) {
        synchronized(submissionLock) {
            if (activeBinding !== next.activeBinding) {
                activeBinding = next.activeBinding
                lastHeartbeatStart = null
                scheduledInterval = (next.session?.interval ?: 30).coerceAtLeast(MIN_HEARTBEAT_INTERVAL_SECONDS)
                pendingHeartbeat = null
                rejected = false
            }
        }
        if (state.value.binding !== next.binding) {
            calibration = restored
            persistedCalibration = saved
            bindingInterval = next.session?.interval ?: 30
        }
        mutableState.value = next
    }

    fun launchService() {
        ContextCompat.startForegroundService(this, Intent(this, MonitorService::class.java))
    }

    suspend fun revive(tryRebind: Boolean = true) = withContext(Dispatchers.Main.immediate) {
        state.first { it.loaded }
        val connection = listener.refresh()
        val actions = reviveActions(state.value, connection.authorized == true, connection.connected)
        if (tryRebind) checkRebind(connection, actions)
        // Background foreground-service starts can be refused by Android or vendor firmware.
        if (actions.launchService && runCatching { launchService() }.isFailure) {
            connectionDiagnostics.record(DiagnosticEvent.SERVICE_START_DENIED)
        }
    }

    internal fun checkRebind(connection: ListenerStatus, actions: ReviveActions =
        reviveActions(state.value, connection.authorized == true, connection.connected)) {
        val binding = state.value.activeBinding?.takeUnless {
            heartbeat.value.sample?.let { sample -> sample.binding === it && sample.health == HeartbeatHealth.REJECTED } == true
        }
        if (!rebind.shouldRequest(binding.takeIf { actions.requestRebind }, connection, SystemClock.elapsedRealtime())) return
        val requested = runCatching { NotificationListenerService.requestRebind(paymentListener(this)) }.isSuccess
        connectionDiagnostics.record(if (requested) DiagnosticEvent.LISTENER_REBIND_REQUESTED else DiagnosticEvent.LISTENER_REBIND_DENIED)
    }

    internal fun attachHeartbeat(owner: MonitorHeartbeat) {
        synchronized(submissionLock) { heartbeatOwner = owner }
    }

    internal fun detachHeartbeat(owner: MonitorHeartbeat) {
        synchronized(submissionLock) { if (heartbeatOwner === owner) heartbeatOwner = null }
    }

    internal fun wakeHeartbeat(trigger: HeartbeatTrigger) {
        heartbeatOwner?.wake(trigger)
    }

    internal fun heartbeatSession(owner: MonitorHeartbeat, binding: Any): Credential? = synchronized(submissionLock) {
        state.value.takeIf { permits(owner, binding) && it.activeBinding === binding }?.session
    }

    internal fun heartbeatDeadline(binding: Any): Long? = synchronized(submissionLock) {
        deadline().takeIf { binding === activeBinding }
    }

    private fun permits(owner: MonitorHeartbeat, binding: Any) =
        heartbeatOwner === owner && activeBinding === binding && !rejected

    private fun deadline() = lastHeartbeatStart?.plus(scheduledInterval * 1_000L)

    internal fun enqueueHeartbeat(owner: MonitorHeartbeat, binding: Any, generation: Long, submit: () -> Unit): Long? =
        synchronized(submissionLock) {
            if (!permits(owner, binding) || !listener.isCurrent(generation)) return null
            val now = SystemClock.elapsedRealtime()
            if (deadline()?.let { now < it } == true) return null
            submit()
            lastHeartbeatStart = now
            now
        }

    internal fun publishHeartbeat(owner: MonitorHeartbeat, sample: HeartbeatSample, commit: HeartbeatCommit?): Boolean {
        synchronized(submissionLock) {
            if (!permits(owner, sample.binding)) return false
            if (sample.health == HeartbeatHealth.REJECTED) rejected = true
            else if (!listener.isCurrent(sample.listenerGeneration)) return false
            commit?.answer?.let { scheduledInterval = it.interval.coerceAtLeast(MIN_HEARTBEAT_INTERVAL_SECONDS) }
            // A later completed attempt supersedes an unconsumed candidate, including on HTTP failure.
            pendingHeartbeat = commit
        }
        mutableHeartbeat.update { if ((it.sample?.attempt ?: 0) < sample.attempt) HeartbeatRuntime(sample) else it }
        if (commit != null) heartbeatCommits.trySend(Unit)
        return true
    }

    private suspend fun applyLatestHeartbeat() = sessionLock.withLock {
        listener.refresh()
        val now = ClockAnchor.now()
        val (commit, measured) = synchronized(submissionLock) {
            val latest = pendingHeartbeat ?: return@withLock
            pendingHeartbeat = null
            if (latest.sample.binding !== activeBinding) return@withLock
            if (latest.answer != null) {
                if (!permits(latest.owner, latest.sample.binding) || !listener.isCurrent(latest.sample.listenerGeneration)) {
                    return@withLock
                }
            }
            latest to latest.answer?.calibration?.takeIf { it.anchor.sameClock(now) }
        }
        val answer = commit.answer
        if (answer == null) {
            forgetLocked()
            return@withLock
        }
        val dispatchDelay = now.elapsed - commit.finishedAt
        if (dispatchDelay >= 1_000) {
            connectionDiagnostics.timed(DiagnosticEvent.HEARTBEAT_COMMIT_DELAY, commit.sample.attempt, dispatchDelay)
        }
        val current = state.value
        val session = requireNotNull(current.session)
        if (measured != null) calibration = measured
        mutableState.value = current.copy(
            session = session.copy(interval = answer.interval.coerceAtLeast(MIN_HEARTBEAT_INTERVAL_SECONDS)),
            banned = answer.banned,
        )
        if (measured != null) persistCalibration(session, measured)
    }

    // sessionLock orders persistence with bind/start/forget. The heartbeat scheduler never takes it.
    private suspend fun persistCalibration(session: Credential, measured: ClockCalibration) {
        val saved = persistedCalibration
        if (saved != null && saved.anchor.sameClock(ClockAnchor.now()) && saved.anchor.sameClock(measured.anchor) &&
            abs(saved.offsetMillis - measured.offsetMillis) < 1_000) return
        val written = withContext(Dispatchers.IO) {
            if (!measured.anchor.sameClock(ClockAnchor.now())) return@withContext false
            // The runtime interval lives in MonitorState. Keep the binding-time value in the vault.
            vault.save(session.copy(interval = bindingInterval), measured, bootCount)
            true
        }
        if (written) persistedCalibration = measured
    }

    suspend fun forget(deviceId: String) = sessionLock.withLock {
        if (mutableState.value.session?.deviceId != deviceId) return@withLock
        forgetLocked()
    }

    internal suspend fun forgetBinding(binding: Any) = sessionLock.withLock {
        if (state.value.activeBinding === binding) forgetLocked()
    }

    private suspend fun forgetLocked() {
        withContext(Dispatchers.IO) { vault.clear() }
        publishState(MonitorState(loaded = true))
        MonitorNotifications.stopped(this)
        pruneLocked()
    }

    internal fun sampleDelivery(now: Long): Long? {
        if (lastDeliverySample?.let { now - it < 30_000 } == true) return null
        lastDeliverySample = now
        return connectionDiagnostics.nextSequence().also { connectionDiagnostics.listenerPosted(it) }
    }

    internal suspend fun capture(
        notice: PaymentNotice, scopeAtDelivery: String?, deliveredAt: ClockAnchor = ClockAnchor.now(),
    ): Boolean = sessionLock.withLock {
        val channel = Channel.entries.firstOrNull { it.packageName == notice.packageName } ?: return@withLock false
        val parsed = parseReceipt(notice)
        val diagnostic = channel.wire.takeIf { isDiagnostic(notice) }
        if (parsed == null && diagnostic == null) return@withLock false
        val offset = calibration?.takeIf { it.anchor.sameClock(deliveredAt) }?.offsetMillis ?: 0
        val session = state.value.session?.takeIf { it.deviceId == scopeAtDelivery }?.copy(offsetMillis = offset)
        val queued = database.capture(notice, parsed, diagnostic, session, System.currentTimeMillis())
        if (queued) uploads.trySend(Unit)
        queued
    }

    suspend fun prune() {
        state.first { it.loaded }
        sessionLock.withLock { pruneLocked() }
    }

    private suspend fun pruneLocked() {
        val scope = state.value.session?.deviceId.orEmpty()
        val cutoff = System.currentTimeMillis() - WEEK
        database.dao().apply {
            pruneDiagnostics(cutoff)
            pruneStamps(cutoff, scope)
            pruneReceipts(cutoff, scope)
        }
    }
}

internal data class ReviveActions(val launchService: Boolean, val requestRebind: Boolean)

internal fun reviveActions(state: MonitorState, hasNotificationAccess: Boolean, listenerConnected: Boolean): ReviveActions {
    val active = state.loaded && state.session?.started == true && hasNotificationAccess
    return ReviveActions(active, active && !listenerConnected)
}

class RetentionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        (applicationContext as MonitorApp).prune()
        return Result.success()
    }
}
