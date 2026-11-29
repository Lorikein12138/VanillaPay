package com.vanillapay.monitor

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.vanillapay.monitor.parse.Channel
import com.vanillapay.monitor.parse.PaymentNotice
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class PaymentNotificationListener : NotificationListenerService() {
    private val instance = Any()

    override fun onCreate() {
        super.onCreate()
        val app = application as MonitorApp
        app.listener.created(instance)
        // The system is already binding this listener.
        app.scope.launch { app.revive(tryRebind = false) }
    }

    override fun onListenerConnected() {
        val app = application as MonitorApp
        app.listener.connected(instance)
        app.scope.launch { app.revive() }
    }

    override fun onListenerDisconnected() {
        val app = application as MonitorApp
        app.listener.disconnected(instance)
        app.scope.launch { app.revive() }
    }

    override fun onDestroy() {
        (application as MonitorApp).listener.destroyed(instance)
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (Channel.entries.none { it.packageName == sbn.packageName }) return
        val arrivedAt = ClockAnchor.now()
        val notification = sbn.notification
        val summary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: notification.extras.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        val notice = PaymentNotice(sbn.key, sbn.packageName, sbn.postTime, notification.`when`, title, body)
        val app = application as MonitorApp
        val delivered = app.state.value
        val sample = app.sampleDelivery(arrivedAt.elapsed)
        app.scope.launch {
            val state = if (delivered.loaded) delivered else app.state.first { it.loaded }
            val scopeAtDelivery = state.session?.takeIf { it.started && !summary }?.deviceId
            val queued = app.capture(notice, scopeAtDelivery, arrivedAt)
            if (sample != null) app.connectionDiagnostics.listenerCaptured(
                sample, SystemClock.elapsedRealtime() - arrivedAt.elapsed, queued,
            )
        }
    }
}

class ResumeMonitoring : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as MonitorApp
        val pending = goAsync()
        app.scope.launch {
            try {
                app.revive()
            } finally {
                pending.finish()
            }
        }
    }
}
