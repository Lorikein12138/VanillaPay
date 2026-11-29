package com.vanillapay.monitor

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

internal const val HEARTBEAT_EXPIRY_MS = 90_000L
internal const val MIN_HEARTBEAT_INTERVAL_SECONDS = 20
private const val LISTENER_CHECK_MS = 2_000L

internal enum class HeartbeatTrigger { PERIODIC, SCREEN_ON, FOREGROUND, UPLOAD, LISTENER_RECOVERY, PERMISSION_RECOVERY }

internal enum class HeartbeatHealth(val label: String) {
    WAITING("等待心跳"), CONFIRMED("心跳已确认"), FAILED("本次心跳失败"),
    EXPIRED("心跳已过期"), SERVER_OFFLINE("服务端标记设备离线"), REJECTED("设备授权已失效"),
}

internal data class HeartbeatConfirmation(val startedAt: Long, val wallTime: Long)

internal data class HeartbeatSample(
    val binding: Any,
    val listenerGeneration: Long,
    val health: HeartbeatHealth,
    val confirmation: HeartbeatConfirmation?,
    val attempt: Long = 0,
)

internal data class MonitorConnection(
    val access: Boolean,
    val connected: Boolean,
    val heartbeat: HeartbeatHealth,
    val confirmation: HeartbeatConfirmation? = null,
) {
    val listenerLabel get() = when {
        !access -> "通知读取权限已关闭"
        !connected -> "通知监听未连接"
        else -> "监听已连接"
    }

    val confirmationLabel get() = confirmation?.let { "最近确认心跳 ${localTime(it.wallTime, "HH:mm:ss")}" }
}

internal data class HeartbeatRuntime(val sample: HeartbeatSample? = null) {
    fun connection(state: MonitorState, listener: ListenerStatus, now: Long): MonitorConnection {
        val current = sample?.takeIf { it.binding === state.activeBinding }
        val confirmation = current?.confirmation
        val health = when {
            current?.health == HeartbeatHealth.REJECTED -> HeartbeatHealth.REJECTED
            confirmation != null && now - confirmation.startedAt >= HEARTBEAT_EXPIRY_MS -> HeartbeatHealth.EXPIRED
            current == null || current.listenerGeneration != listener.generation || !listener.connected -> HeartbeatHealth.WAITING
            else -> current.health
        }
        return MonitorConnection(listener.authorized == true, listener.connected, health, confirmation)
    }
}

internal data class HeartbeatCommit(
    val owner: MonitorHeartbeat,
    val sample: HeartbeatSample,
    val answer: Heartbeat?,
    val finishedAt: Long,
)

// A single service-owned thread runs the timer and resumes asynchronous OkHttp calls.
// No part of the request loop awaits Main, Room, or the credential writer.
internal class MonitorHeartbeat(private val app: MonitorApp) {
    private val elapsed = SystemClock::elapsedRealtime
    private val dispatcher = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "monitor-heartbeat")
    }.apply { removeOnCancelPolicy = true }.asCoroutineDispatcher()
    private val job = Job()
    private val wakeSignal = Channel<HeartbeatTrigger>(Channel.CONFLATED)
    private val mainProbePending = AtomicBoolean()

    fun start() {
        CoroutineScope(job + dispatcher).launch {
            app.state.map { it.activeBinding }.distinctUntilChanged().collectLatest { binding ->
                if (binding != null) run(binding)
            }
        }
    }

    fun wake(trigger: HeartbeatTrigger) {
        wakeSignal.trySend(trigger)
    }

    fun close() {
        job.cancel()
        wakeSignal.close()
        // Cancellation still needs the dispatcher to unwind the suspended call and timer.
        job.invokeOnCompletion { dispatcher.close() }
    }

    private suspend fun run(binding: Any) {
        val firstDue = elapsed()
        var trigger = HeartbeatTrigger.PERIODIC
        var confirmation = app.heartbeat.value.sample?.takeIf { it.binding === binding }?.confirmation
        val diagnostics = app.connectionDiagnostics

        while (true) {
            currentCoroutineContext().ensureActive()
            val session = app.heartbeatSession(this, binding) ?: return
            val listener = app.listener.refresh()
            val now = elapsed()
            val due = app.heartbeatDeadline(binding) ?: firstDue
            if (!listener.connected || now < due) {
                val wait = if (listener.connected) (due - now).coerceAtMost(LISTENER_CHECK_MS) else LISTENER_CHECK_MS
                trigger = withTimeoutOrNull(wait) { wakeSignal.receive() } ?: HeartbeatTrigger.PERIODIC
                continue
            }
            val reason = wakeSignal.tryReceive().getOrNull() ?: trigger
            trigger = HeartbeatTrigger.PERIODIC
            val lag = (now - due).coerceAtLeast(0)
            val timing = HeartbeatTiming(diagnostics.nextSequence(), elapsed)
            probeMain(timing.attempt, now, lag)
            var started = now
            val answer = try {
                diagnostics.observeHeartbeat(lag, elapsed, timing, reason) {
                    app.api.heartbeat(session, timing) { submit ->
                        app.listener.refresh()
                        val acceptedAt = app.enqueueHeartbeat(this, binding, listener.generation, submit)
                        if (acceptedAt == null) false else {
                            started = acceptedAt
                            true
                        }
                    }
                }
            } catch (_: HeartbeatSubmissionSkipped) {
                continue
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (failure is ApiFailure && failure.unauthorized) {
                    val rejected = HeartbeatSample(binding, listener.generation, HeartbeatHealth.REJECTED, confirmation, timing.attempt)
                    app.publishHeartbeat(this, rejected, HeartbeatCommit(this, rejected, null, elapsed()))
                    return
                }
                null
            }

            currentCoroutineContext().ensureActive()
            val finishedAt = elapsed()
            val wallTime = System.currentTimeMillis()
            app.listener.refresh()
            val health = when (answer?.online) {
                true -> HeartbeatHealth.CONFIRMED
                false -> HeartbeatHealth.SERVER_OFFLINE
                null -> HeartbeatHealth.FAILED
            }
            val sample = HeartbeatSample(binding, listener.generation, health,
                if (answer == null) confirmation else HeartbeatConfirmation(started, wallTime), timing.attempt)
            if (app.publishHeartbeat(this, sample, answer?.let { HeartbeatCommit(this, sample, it, finishedAt) })) {
                confirmation = sample.confirmation
            }
        }
    }

    private fun probeMain(attempt: Long, started: Long, scheduleDelay: Long) {
        if (!mainProbePending.compareAndSet(false, true)) return
        app.scope.launch {
            mainProbePending.set(false)
            val delay = (elapsed() - started).coerceAtLeast(0)
            if (delay >= 1_000 || scheduleDelay >= 2_000) {
                app.connectionDiagnostics.timed(DiagnosticEvent.MAIN_DISPATCH, attempt, delay)
            }
        }
    }
}
