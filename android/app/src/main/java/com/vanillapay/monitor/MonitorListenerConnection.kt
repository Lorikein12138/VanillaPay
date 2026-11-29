package com.vanillapay.monitor

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal fun paymentListener(context: Context) = ComponentName(context, PaymentNotificationListener::class.java)

fun notificationAccess(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 27) {
        context.getSystemService(NotificationManager::class.java)
            .isNotificationListenerAccessGranted(paymentListener(context))
    } else {
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
    }

internal enum class ListenerPhase { WAITING, CONNECTED, DISCONNECTED }

internal data class ListenerStatus(
    val authorized: Boolean? = null,
    val instance: Any? = null,
    val phase: ListenerPhase = ListenerPhase.WAITING,
    val generation: Long = 0,
    val grantGeneration: Long = 0,
) {
    val connected get() = authorized == true && phase == ListenerPhase.CONNECTED
}

internal class MonitorListenerConnection(
    private val submissionLock: Any,
    private val access: () -> Boolean,
    private val changed: (DiagnosticEvent) -> Unit,
) {
    private val mutableState = MutableStateFlow(ListenerStatus())
    val state = mutableState.asStateFlow()
    @Volatile private var current = ListenerStatus()

    // Called while holding submissionLock by the request and response commit paths.
    fun isCurrent(generation: Long) = current.connected && current.generation == generation

    // The service can check the system grant while Main is stalled. Retry a query if a
    // callback or another grant check published a newer state while it was in progress.
    fun refresh(): ListenerStatus {
        while (true) {
            val old = current
            val authorized = access()
            val updated = synchronized(submissionLock) {
                if (current !== old) null
                else if (old.authorized == authorized) old
                else old.copy(
                    authorized = authorized,
                    phase = if (authorized) old.phase else ListenerPhase.WAITING,
                    generation = old.generation + 1,
                    grantGeneration = old.grantGeneration + 1,
                ).also { current = it }
            } ?: continue
            if (updated !== old) {
                publish(updated, when {
                    !authorized -> DiagnosticEvent.PERMISSION_SKIPPED
                    old.authorized == false -> DiagnosticEvent.PERMISSION_RESTORED
                    else -> null
                })
            }
            return current
        }
    }

    fun created(instance: Any) = transition(DiagnosticEvent.LISTENER_CREATED) {
        it.copy(instance = instance, phase = ListenerPhase.WAITING)
    }

    fun connected(instance: Any) {
        refresh()
        transition(DiagnosticEvent.LISTENER_CONNECTED) {
            if (it.instance === instance && it.authorized == true) it.copy(phase = ListenerPhase.CONNECTED) else it
        }
    }

    fun disconnected(instance: Any) = transition(DiagnosticEvent.LISTENER_DISCONNECTED) {
        if (it.instance === instance) it.copy(phase = ListenerPhase.DISCONNECTED) else it
    }

    fun destroyed(instance: Any) = transition(DiagnosticEvent.LISTENER_DESTROYED) {
        if (it.instance === instance) it.copy(instance = null, phase = ListenerPhase.DISCONNECTED) else it
    }

    private inline fun transition(event: DiagnosticEvent, change: (ListenerStatus) -> ListenerStatus) {
        val next = synchronized(submissionLock) {
            val old = current
            val updated = change(old)
            if (updated == old) return
            updated.copy(generation = old.generation + 1).also { current = it }
        }
        publish(next, event)
    }

    private fun publish(status: ListenerStatus, event: DiagnosticEvent?) {
        // Publish outside the enqueue lock. Flow collectors and diagnostics can run user code.
        mutableState.update { if (it.generation < status.generation) status else it }
        event?.let(changed)
    }
}

internal class ListenerRebind {
    private var binding: Any? = null
    private var grantGeneration = 0L
    private var initialDue = 0L
    private var requestDue = 0L
    private var lastRequest: Long? = null
    private var backoff = 30_000L

    // Main only. Keep the global request cooldown across recovery rounds and bindings.
    fun shouldRequest(activeBinding: Any?, listener: ListenerStatus, now: Long): Boolean {
        if (activeBinding == null || listener.authorized != true || listener.connected) {
            binding = null
            return false
        }
        if (binding !== activeBinding || grantGeneration != listener.grantGeneration) {
            binding = activeBinding
            grantGeneration = listener.grantGeneration
            initialDue = now + 3_000
            requestDue = 0
            backoff = 30_000
        }
        if (listener.phase == ListenerPhase.WAITING && now < initialDue) return false
        if (now < requestDue || lastRequest?.let { now - it < 30_000 } == true) return false
        lastRequest = now
        requestDue = now + backoff
        backoff = (backoff * 2).coerceAtMost(120_000)
        return true
    }
}
