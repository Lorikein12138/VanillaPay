package com.vanillapay.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.io.IOException
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.coroutines.coroutineContext

internal fun todayStart(): Long = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

internal fun yuan(cents: Long) = "¥${BigDecimal.valueOf(cents, 2).toPlainString()}"

internal fun localTime(millis: Long, format: String): String = DateTimeFormatter.ofPattern(format)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

class MonitorService : Service() {
    private val tasks = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as MonitorApp
    private val dao get() = app.database.dao()
    private val diagnostics get() = app.connectionDiagnostics
    private lateinit var heartbeat: MonitorHeartbeat
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) heartbeat.wake(HeartbeatTrigger.SCREEN_ON)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        diagnostics.record(DiagnosticEvent.SERVICE_CREATED)
        val initial = MonitorNotifications.waiting
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, MonitorNotifications.ID, MonitorNotifications.build(this, initial), type)
        heartbeat = MonitorHeartbeat(app)
        app.attachHeartbeat(heartbeat)
        heartbeat.start()
        ContextCompat.registerReceiver(this, screenOn, IntentFilter(Intent.ACTION_SCREEN_ON), ContextCompat.RECEIVER_NOT_EXPORTED)
        tasks.launch {
            app.state.map { state -> state.loaded to state.activeBinding }
                .distinctUntilChanged().collectLatest { (loaded, binding) ->
                    if (!loaded) return@collectLatest
                    if (binding == null) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        if (app.state.value.session == null) MonitorNotifications.stopped(this@MonitorService)
                        stopSelf()
                        return@collectLatest
                    }
                    coroutineScope {
                        launch { upload(binding) }
                        launch { notifications(binding, initial) }
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        diagnostics.record(if (intent == null) DiagnosticEvent.STICKY_RESTART else DiagnosticEvent.SERVICE_STARTED)
        return START_STICKY
    }

    override fun onDestroy() {
        app.detachHeartbeat(heartbeat)
        heartbeat.close()
        tasks.cancel()
        unregisterReceiver(screenOn)
        diagnostics.record(DiagnosticEvent.SERVICE_DESTROYED)
        super.onDestroy()
    }

    private fun session(binding: Any): Credential? {
        val state = app.state.value
        return state.session.takeIf { state.activeBinding === binding }
    }

    private suspend fun upload(binding: Any) {
        while (coroutineContext.isActive) {
            val session = session(binding) ?: return
            val id = session.deviceId
            val now = System.currentTimeMillis()
            val receipt = dao.next(id, now)
            if (receipt == null) {
                val next = dao.nextRetry(id)
                if (next == null) app.uploads.receive()
                else withTimeoutOrNull((next - now).coerceIn(1, 300_000)) { app.uploads.receive() }
                continue
            }
            try {
                val result = app.api.report(session, receipt.payload)
                dao.complete(receipt.eventId, if (result.matched) MATCHED else UNMATCHED,
                    result.tradeNo ?: result.reason, System.currentTimeMillis())
                if (session(binding) != null) heartbeat.wake(HeartbeatTrigger.UPLOAD)
            } catch (e: ApiFailure) {
                if (e.unauthorized) { app.forgetBinding(binding); return }
                if (e.retryable) retry(receipt) else dao.complete(receipt.eventId, FAILED, e.code.ifBlank { "HTTP ${e.status}" }, System.currentTimeMillis())
            } catch (_: IOException) {
                retry(receipt)
            } catch (_: JSONException) {
                retry(receipt)
            }
        }
    }

    private suspend fun retry(receipt: Receipt) {
        dao.retry(receipt.eventId, (receipt.attempts + 1).coerceAtMost(30), System.currentTimeMillis() + retryDelay(receipt.attempts))
    }

    private suspend fun notifications(binding: Any, initial: NoticeCopy) = coroutineScope {
        var previous = initial
        val statistics = MutableStateFlow<NoticeStatistics?>(null)
        val statisticsJob = launch {
            while (isActive) {
                val id = session(binding)?.deviceId ?: return@launch
                val pending = dao.pending(id).first()
                val reported = dao.reported(id, todayStart()).first()
                val last = dao.recent(id).first().firstOrNull { it.status == MATCHED || it.status == UNMATCHED }
                statistics.value = NoticeStatistics(reported, pending, last)
                delay(2_000)
            }
        }
        val changes = combine(app.listener.state, app.heartbeat.map { it.sample }, statistics, ::Triple)
        try {
            while (isActive) {
                val state = app.state.value
                if (state.activeBinding !== binding) return@coroutineScope
                val listener = app.listener.refresh()
                app.checkRebind(listener)
                val runtime = app.heartbeat.value
                val currentStats = statistics.value
                val connection = runtime.connection(state, listener, SystemClock.elapsedRealtime())
                val copy = MonitorNotifications.monitoring(connection, currentStats)
                if (copy != previous) {
                    MonitorNotifications.post(this@MonitorService, copy)
                    previous = copy
                }
                withTimeoutOrNull(2_000) {
                    changes.first { it.first != listener || it.second != runtime.sample || it.third != currentStats }
                }
            }
        } finally {
            statisticsJob.cancel()
        }
    }
}

internal data class NoticeStatistics(val reported: Int, val pending: Int, val last: Receipt?)

data class NoticeCopy(val status: String?, val title: String, val body: String)

object MonitorNotifications {
    const val ID = 100
    private const val CHANNEL = "monitor-status"
    internal val waiting = NoticeCopy("等待心跳", "收款监控", "正在检查通知监听")
    private val stopped = NoticeCopy("已停止", "这台手机已解绑", "不再上报到账，轻点重新绑定")

    internal fun monitoring(connection: MonitorConnection, statistics: NoticeStatistics?): NoticeCopy {
        val detail = listOfNotNull(
            connection.listenerLabel.takeUnless { connection.connected },
            connection.heartbeat.label.takeUnless { connection.heartbeat == HeartbeatHealth.CONFIRMED },
        ).joinToString(" · ")
        val summary = listOfNotNull(
            detail.takeIf { it.isNotEmpty() },
            connection.confirmationLabel,
            statistics?.let { "今日已上报 ${it.reported} 笔" + if (it.pending > 0) "，待上传 ${it.pending} 笔" else "" },
            statistics?.last?.let { "最近一笔 ${yuan(it.cents)}（${localTime(it.occurredAt, "HH:mm")}）" },
        )
        return NoticeCopy(null, "收款监控", summary.joinToString("\n"))
    }

    fun stopped(context: Context) = post(context, stopped)

    fun post(context: Context, copy: NoticeCopy) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java).notify(ID, build(context, copy))
    }

    fun build(context: Context, copy: NoticeCopy): Notification {
        val channel = NotificationChannel(CHANNEL, "收款监听", NotificationManager.IMPORTANCE_DEFAULT).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            enableLights(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
        manager.deleteNotificationChannel("payment-monitor")
        val activeChannel = manager.getNotificationChannel(CHANNEL)
        // setSilent creates a "silent" group on AndroidX. Only force it if the channel can alert.
        val suppressChannelAlert = activeChannel?.let { it.sound != null || it.shouldVibrate() } == true
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ContextCompat.getColor(context, R.color.notification_accent))
            .setColorized(true)
            .setContentTitle(copy.title)
            .setContentText(copy.body)
            .setSubText(copy.status)
            .setStyle(NotificationCompat.BigTextStyle().bigText(copy.body))
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setSilent(suppressChannelAlert)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
    }
}
