package com.vanillapay.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.vanillapay.monitor.parse.Channel
import com.vanillapay.monitor.parse.PaymentNotice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowApplication
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReviveActionsTest {
    private val session = Credential("https://example.test/", "device-a", "fixture", "Phone", 0, 60, 0, started = true)

    @Test fun onlyStartedAuthorizedSessionsCanReviveAndOnlyDisconnectedListenersRebind() {
        assertEquals(ReviveActions(false, false), reviveActions(MonitorState(session = session), true, false))
        assertEquals(ReviveActions(false, false), reviveActions(MonitorState(loaded = true), true, false))
        val state = MonitorState(loaded = true, session = session)
        assertEquals(ReviveActions(false, false), reviveActions(state.copy(session = session.copy(started = false)), true, false))
        assertEquals(ReviveActions(false, false), reviveActions(state, false, false))
        assertEquals(ReviveActions(true, false), reviveActions(state, true, true))
        assertEquals(ReviveActions(true, true), reviveActions(state, true, false))
    }

    @Test fun rebindWaitsForColdBindingAndCapsBackoffAcrossRecoveryRounds() {
        val rebind = ListenerRebind()
        val binding = Any()
        val waiting = ListenerStatus(authorized = true)
        val disconnected = waiting.copy(phase = ListenerPhase.DISCONNECTED)
        assertFalse(rebind.shouldRequest(binding, waiting, 0))
        assertFalse(rebind.shouldRequest(binding, waiting, 2_999))
        assertTrue(rebind.shouldRequest(binding, waiting, 3_000))
        assertFalse(rebind.shouldRequest(binding, disconnected, 32_999))
        assertTrue(rebind.shouldRequest(binding, disconnected, 33_000))
        assertFalse(rebind.shouldRequest(binding, disconnected, 92_999))
        assertTrue(rebind.shouldRequest(binding, disconnected, 93_000))
        assertFalse(rebind.shouldRequest(binding, disconnected, 212_999))
        assertTrue(rebind.shouldRequest(binding, disconnected, 213_000))
        assertFalse(rebind.shouldRequest(binding, disconnected, 332_999))
        assertTrue(rebind.shouldRequest(binding, disconnected, 333_000))
        assertFalse(rebind.shouldRequest(binding, waiting.copy(phase = ListenerPhase.CONNECTED), 335_000))
        assertFalse(rebind.shouldRequest(Any(), disconnected.copy(authorized = false), 350_000))
        val newBinding = Any()
        assertFalse(rebind.shouldRequest(newBinding, disconnected, 362_999))
        assertTrue(rebind.shouldRequest(newBinding, disconnected, 363_000))
        assertTrue(rebind.shouldRequest(newBinding, disconnected, 393_000))
        assertFalse(rebind.shouldRequest(null, disconnected, 600_000))
    }

    @Test fun heartbeatExpiresAt90SecondsInElapsedTimeAndRequiresSameListenerGeneration() {
        val state = MonitorState(loaded = true, session = session)
        val listener = ListenerStatus(authorized = true, phase = ListenerPhase.CONNECTED, generation = 4)
        val accepted = HeartbeatConfirmation(1_000, 1_795_000_000_000)
        val confirmed = HeartbeatSample(state.binding, 4, HeartbeatHealth.CONFIRMED, accepted)
        val runtime = HeartbeatRuntime(sample = confirmed)
        assertEquals(HeartbeatHealth.CONFIRMED, runtime.connection(state, listener, 90_999).heartbeat)
        assertEquals(HeartbeatHealth.CONFIRMED, runtime.copy(sample = confirmed.copy(
            confirmation = accepted.copy(wallTime = 0),
        )).connection(state, listener, 90_999).heartbeat)
        val expired = runtime.connection(state, listener, 91_000)
        assertTrue(expired.connected)
        assertEquals(HeartbeatHealth.EXPIRED, expired.heartbeat)
        assertEquals(accepted, expired.confirmation)
        assertEquals(HeartbeatHealth.WAITING, runtime.connection(state, listener.copy(generation = 5), 15_000).heartbeat)
        assertEquals(HeartbeatHealth.WAITING, runtime.connection(state.copy(binding = Any()), listener, 15_000).heartbeat)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = MonitorApp::class, sdk = [35], shadows = [ShadowMonitorAppStartup::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MonitorReviveTest {
    private lateinit var app: MonitorApp
    private val session = Credential("https://example.test/", "device-a", "fixture", "Phone", 0, 60, 0, started = true)

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as MonitorApp
    }

    @After fun tearDown() {
        app.scope.cancel()
    }

    @Test fun listenerStartsMonitorWhenCreatedConnectedAndDisconnected() {
        setNotificationAccess(true)
        setState(MonitorState(loaded = true, session = session))
        val service = Robolectric.buildService(PaymentNotificationListener::class.java).create()
        try {
            val monitor = ComponentName(app, MonitorService::class.java)
            assertEquals("create", monitor, shadowOf(app).nextStartedService?.component)
            service.get().onListenerConnected()
            assertTrue(app.listener.state.value.connected)
            assertEquals("connect", monitor, shadowOf(app).nextStartedService?.component)
            service.get().onListenerDisconnected()
            assertFalse(app.listener.state.value.connected)
            assertEquals("disconnect", monitor, shadowOf(app).nextStartedService?.component)
            val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
            assertTrue(history.contains("event=LISTENER_CONNECTED"))
            assertTrue(history.contains("event=LISTENER_DISCONNECTED"))
        } finally {
            service.destroy()
        }
    }

    @Test fun listenerDoesNotStartMonitorWhenPausedNotStartedOrUnbound() {
        val cases = listOf(
            Triple("paused", MonitorState(loaded = true, session = session), false),
            Triple("not started", MonitorState(loaded = true, session = session.copy(started = false)), true),
            Triple("unbound or stopped", MonitorState(loaded = true), true),
        )
        for ((label, state, hasAccess) in cases) {
            setNotificationAccess(hasAccess)
            setState(state)
            val service = Robolectric.buildService(PaymentNotificationListener::class.java).create()
            try {
                assertNull("$label on create", shadowOf(app).nextStartedService)
                service.get().onListenerConnected()
                assertNull("$label on connect", shadowOf(app).nextStartedService)
                service.get().onListenerDisconnected()
                assertNull("$label on disconnect", shadowOf(app).nextStartedService)
            } finally {
                service.destroy()
            }
        }
    }

    @Test fun listenerWaitsUntilTheStartedSessionIsLoaded() {
        setNotificationAccess(true)
        setState(MonitorState(session = session))
        val service = Robolectric.buildService(PaymentNotificationListener::class.java).create()
        try {
            assertNull("create before load", shadowOf(app).nextStartedService)
            service.get().onListenerConnected()
            assertNull("connect before load", shadowOf(app).nextStartedService)

            setState(MonitorState(loaded = true, session = session))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(ComponentName(app, MonitorService::class.java), shadowOf(app).nextStartedService?.component)
        } finally {
            service.destroy()
        }
    }

    @Test fun foregroundNotificationUsesSilentDefaultImportanceChannel() {
        val manager = app.getSystemService(NotificationManager::class.java)
        val notice = MonitorNotifications.build(app, MonitorNotifications.waiting)
        val channel = manager.getNotificationChannel(notice.channelId)
        assertEquals("monitor-status", channel.id)
        assertEquals("收款监听", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertNull(channel.sound)
        assertFalse(channel.shouldVibrate())
        assertFalse(channel.canShowBadge())
        assertFalse(channel.shouldShowLights())
        assertEquals(Notification.VISIBILITY_PRIVATE, channel.lockscreenVisibility)
    }

    @Test fun foregroundNotificationRemovesOnlyTheLegacyChannel() {
        val manager = app.getSystemService(NotificationManager::class.java)
        val legacy = NotificationChannel("payment-monitor", "收款监听", NotificationManager.IMPORTANCE_LOW)
        val other = NotificationChannel("other", "其他", NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannels(listOf(legacy, other))
        assertNotNull(manager.getNotificationChannel("payment-monitor"))

        MonitorNotifications.build(app, MonitorNotifications.waiting)

        assertNull(manager.getNotificationChannel("payment-monitor"))
        assertNotNull(manager.getNotificationChannel("other"))
    }

    @Test fun foregroundNotificationShowsImmediatelyAndSilentlyWithServiceRanking() {
        val notice = MonitorNotifications.build(app, MonitorNotifications.waiting)
        // Read the platform's display policy from the built notification (hidden from the SDK stubs).
        assertTrue(ReflectionHelpers.callInstanceMethod<Boolean>(notice, "shouldShowForegroundImmediately"))
        assertTrue(notice.extras.getBoolean(Notification.EXTRA_COLORIZED))
        assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(NotificationCompat.CATEGORY_SERVICE, notice.category)
        @Suppress("DEPRECATION")
        assertEquals(NotificationCompat.PRIORITY_MAX, notice.priority)
        assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
        assertNull(notice.group)
        assertEquals(Notification.GROUP_ALERT_ALL, notice.groupAlertBehavior)
        assertTrue(notice.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun foregroundNotificationStaysSilentWhenAnExistingChannelCanAlert() {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel("monitor-status", "收款监听", NotificationManager.IMPORTANCE_DEFAULT).apply {
                enableVibration(true)
            },
        )

        val notice = MonitorNotifications.build(app, MonitorNotifications.waiting)

        assertTrue(manager.getNotificationChannel(notice.channelId).shouldVibrate())
        assertEquals(Notification.GROUP_ALERT_SUMMARY, notice.groupAlertBehavior)
    }

    @Test fun foregroundNotificationStateUpdateReusesIdAndKeepsOnlyAlertOnce() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        val initial = MonitorNotifications.waiting
        MonitorNotifications.post(app, initial)
        val first = manager.activeNotifications.single()
        assertEquals(100, first.id)
        assertEquals(initial.status, first.notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))

        val paused = MonitorNotifications.monitoring(MonitorConnection(false, false, HeartbeatHealth.WAITING), null)
        MonitorNotifications.post(app, paused)
        val active = manager.activeNotifications
        assertEquals(1, active.size)
        val second = active.single()
        assertEquals(first.id, second.id)
        assertTrue(second.notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.contains("通知读取权限已关闭") == true)
        assertNull(second.notification.group)
        assertTrue(second.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun lostHeartbeatResponseAndSuccessfulUploadDoNotAdvanceTheNormalInterval() {
        MockWebServer().use { server ->
            server.start()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString(), interval = 30)))
            setNotificationAccess(true)
            connectListener()
            server.enqueue(MockResponse().setBody("x".repeat(512)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            server.enqueue(MockResponse().setBody("""{"data":{"match_state":"matched","trade_no":"order-1"}}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                service.get().onStartCommand(null, 0, 1)
                assertEquals("/api/v1/device/heartbeat", nextRequestPath(server))
                waitFor { app.heartbeat.value.sample?.health == HeartbeatHealth.FAILED }

                ShadowSystemClock.advanceBy(19, TimeUnit.SECONDS)
                runBlocking {
                    val now = System.currentTimeMillis()
                    app.capture(PaymentNotice("provider", Channel.WeChat.packageName, now, now,
                        "微信支付", "微信支付收款0.01元"), session.deviceId)
                }
                assertEquals("/api/v1/device/receipts", nextRequestPath(server))
                waitFor { runBlocking { app.database.dao().recent(session.deviceId).first().single().status } == MATCHED }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                ShadowSystemClock.advanceBy(11, TimeUnit.SECONDS)
                assertEquals("Bearer fixture", takeHeartbeatWithoutMain(server))
                waitFor {
                    runBlocking { app.connectionDiagnostics.snapshot() }!!.text.lineSequence()
                        .count { it.contains("event=HEARTBEAT_HTTP") && it.endsWith("http_status=503") } == 1
                }
                val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                assertTrue(history.contains("event=STICKY_RESTART"))
                assertTrue(history.contains("event=HEARTBEAT_STARTED schedule_delay_ms="))
                assertFalse(history.contains("order-1"))
                assertFalse(history.contains("微信支付"))
            } finally {
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun alipayReceiptTitleOnlyEnqueuesAndWakesUploadsForMatchingSession() = runBlocking {
        setState(MonitorState(loaded = true, session = session))
        val now = System.currentTimeMillis()
        val notice = alipayTitleNotice.copy(postTime = now, notificationTime = now)
        val dao = app.database.dao()
        try {
            for (scope in listOf(null, "another-device")) {
                app.capture(notice, scope)
                assertEquals(5000L, dao.diagnostics().first().single().cents)
                assertEquals(0, dao.pending(session.deviceId).first())
                assertTrue(app.uploads.tryReceive().isFailure)
            }
            app.capture(notice, session.deviceId)
            val queued = dao.recent(session.deviceId).first().single()
            assertEquals(QUEUED, queued.status)
            assertEquals(5000L, queued.cents)
            assertTrue(app.uploads.tryReceive().isSuccess)
            app.capture(notice, session.deviceId)
            assertEquals(1, dao.pending(session.deviceId).first())
            assertTrue(app.uploads.tryReceive().isFailure)
        } finally {
            app.database.close()
        }
    }

    @Test fun deliveredReceiptStillEntersQueueWhenListenerIsLocallyDisconnected() {
        setState(MonitorState(loaded = true, session = session))
        setNotificationAccess(false)
        val listener = Robolectric.buildService(PaymentNotificationListener::class.java).create()
        try {
            listener.get().onListenerDisconnected()
            val now = System.currentTimeMillis()
            val packageName = Channel.WeChat.packageName
            val notice = Notification.Builder(app, "test").setWhen(now)
                .setContentTitle("微信支付").setContentText("微信支付收款0.01元").build()
            @Suppress("DEPRECATION")
            listener.get().onNotificationPosted(StatusBarNotification(
                packageName, packageName, 1, null, 0, 0, 0, notice, Process.myUserHandle(), now,
            ))
            waitFor { runBlocking { app.database.dao().pending(session.deviceId).first() } == 1 }
            assertFalse(app.listener.state.value.connected)
            waitFor {
                val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                history.contains("event=LISTENER_POSTED") &&
                    history.lineSequence().any { it.contains("event=LISTENER_CAPTURE_FINISHED") && it.endsWith("queued=true") }
            }
        } finally {
            listener.destroy()
            app.database.close()
        }
    }

    @Test fun heartbeatSkipsWithoutPermissionAndLogsOnlyOneSkipAndRecovery() {
        MockWebServer().use { server ->
            server.start()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString())))
            setNotificationAccess(false)
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                val looper = shadowOf(Looper.getMainLooper())
                awaitBackground { app.listener.state.value.authorized == false }
                looper.idleFor(6, TimeUnit.SECONDS)
                assertEquals(0, server.requestCount)
                setNotificationAccess(true)
                app.listener.refresh()
                assertFalse(app.listener.state.value.connected)
                assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
                server.enqueue(MockResponse().setResponseCode(503))
                connectListener()
                assertEquals("/api/v1/device/heartbeat", nextRequestPath(server))
                val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                assertEquals(1, history.lineSequence().count { it.endsWith("event=PERMISSION_SKIPPED") })
                assertEquals(1, history.lineSequence().count { it.endsWith("event=PERMISSION_RESTORED") })
                assertTrue(history.indexOf("event=PERMISSION_RESTORED") < history.indexOf("event=HEARTBEAT_STARTED"))
            } finally {
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun componentGrantAndCurrentListenerInstanceAreRequired() {
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        manager.setNotificationListenerAccessGranted(ComponentName(app.packageName, "AnotherListener"), true)
        assertFalse(notificationAccess(app))
        setNotificationAccess(true)
        val first = connectListener()
        val second = connectListener()
        val connected = app.listener.state.value
        app.listener.disconnected(first)
        app.listener.destroyed(first)
        app.listener.connected(first)
        assertEquals(connected, app.listener.state.value)

        setNotificationAccess(false)
        assertFalse(app.listener.refresh().connected)
        setNotificationAccess(true)
        assertFalse(app.listener.refresh().connected)
        app.listener.connected(second)
        assertTrue(app.listener.state.value.connected)
        assertTrue(app.listener.state.value.generation > connected.generation)
    }

    @Test fun heartbeatTimerAndServerIntervalWorkWithoutMainAndSkipMissedPeriodsAfterSleep() {
        MockWebServer().use { server ->
            setNotificationAccess(true)
            connectListener()
            val original = session.copy(base = server.url("/").toString())
            setState(MonitorState(loaded = true, session = original))
            repeat(7) { enqueueHeartbeat(server) }
            val sealing = CountDownLatch(1)
            val releaseSeal = CountDownLatch(1)
            installTestVault(app) {
                sealing.countDown()
                check(releaseSeal.await(10, TimeUnit.SECONDS))
            }
            val sessionLock = ReflectionHelpers.getField<Mutex>(app, "sessionLock")
            assertTrue(sessionLock.tryLock())
            ReflectionHelpers.callInstanceMethod<Unit>(app, "startHeartbeatWriter")
            val service = Robolectric.buildService(MonitorService::class.java).create()
            var lockHeld = true
            try {
                var mainRan = false
                Handler(Looper.getMainLooper()).post { mainRan = true }
                val start = SystemClock.elapsedRealtime()
                for (index in 0L..3L) {
                    if (index > 0) ShadowSystemClock.advanceBy(30, TimeUnit.SECONDS)
                    takeHeartbeatWithoutMain(server)
                    awaitBackground { app.heartbeat.value.sample?.confirmation?.startedAt == start + index * 30_000 }
                }
                ShadowSystemClock.advanceBy(5, TimeUnit.SECONDS)
                assertFalse(mainRan)
                assertEquals(60, app.state.value.session?.interval)
                val uptime = SystemClock.uptimeMillis()
                ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(120))
                assertEquals(uptime, SystemClock.uptimeMillis())
                assertEquals(start + 215_000, SystemClock.elapsedRealtime())
                takeHeartbeatWithoutMain(server)
                awaitBackground { app.heartbeat.value.sample?.confirmation?.startedAt == start + 215_000 }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                assertFalse(mainRan)
                val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                assertTrue(history.contains("schedule_delay_ms=95000"))
                assertEquals(5, history.lineSequence().count { it.contains("event=HEARTBEAT_SUCCESS ") })
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(mainRan)
                val resumed = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                assertTrue(resumed.contains("event=MAIN_DISPATCH"))
                ShadowSystemClock.advanceBy(30, TimeUnit.SECONDS)
                takeHeartbeatWithoutMain(server)
                awaitBackground { app.heartbeat.value.sample?.confirmation?.startedAt == start + 245_000 }
                assertEquals(60, app.state.value.session?.interval)
                sessionLock.unlock()
                lockHeld = false
                waitFor { app.state.value.session?.interval == 30 && sealing.count == 0L }
                ShadowSystemClock.advanceBy(30, TimeUnit.SECONDS)
                takeHeartbeatWithoutMain(server)
                awaitBackground { app.heartbeat.value.sample?.confirmation?.startedAt == start + 275_000 }
                assertEquals(1L, releaseSeal.count)
                releaseSeal.countDown()
                waitFor {
                    if (!sessionLock.tryLock()) false else {
                        sessionLock.unlock()
                        true
                    }
                }
                assertFalse(runBlocking { app.connectionDiagnostics.snapshot() }!!.text.contains("event=HEARTBEAT_PERSIST_FAILED"))
                assertEquals(HeartbeatHealth.CONFIRMED, app.heartbeat.value.sample?.health)
            } finally {
                releaseSeal.countDown()
                if (lockHeld) sessionLock.unlock()
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun repeatedStartsAndWakesKeepOneRequestAndDropHintsAfterSuccess() {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    release.await(5, TimeUnit.SECONDS)
                    return heartbeatResponse()
                }
            }
            setNotificationAccess(true)
            connectListener()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString())))
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                takeHeartbeatWithoutMain(server)
                ShadowSystemClock.advanceBy(10, TimeUnit.SECONDS)
                repeat(10) {
                    service.get().onStartCommand(null, 0, it + 1)
                    app.wakeHeartbeat(HeartbeatTrigger.UPLOAD)
                    app.wakeHeartbeat(HeartbeatTrigger.FOREGROUND)
                    app.wakeHeartbeat(HeartbeatTrigger.SCREEN_ON)
                }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                release.countDown()
                awaitBackground { app.heartbeat.value.sample?.health == HeartbeatHealth.CONFIRMED }
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                assertEquals(1, server.requestCount)
            } finally {
                release.countDown()
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun responseFromDisconnectedListenerDoesNotConfirmTheNewConnection() {
        MockWebServer().use { server ->
            val release = CountDownLatch(1)
            val count = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (count.incrementAndGet() != 1) return MockResponse().setResponseCode(503)
                    release.await(5, TimeUnit.SECONDS)
                    return heartbeatResponse()
                }
            }
            setNotificationAccess(true)
            val instance = connectListener()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString(), interval = 30)))
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                takeHeartbeatWithoutMain(server)
                app.listener.disconnected(instance)
                ShadowSystemClock.advanceBy(3, TimeUnit.SECONDS)
                app.listener.connected(instance)
                release.countDown()
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                assertNull(app.heartbeat.value.sample)
                ShadowSystemClock.advanceBy(27, TimeUnit.SECONDS)
                takeHeartbeatWithoutMain(server)
                awaitBackground { app.heartbeat.value.sample?.health == HeartbeatHealth.FAILED }
                assertEquals(app.listener.state.value.generation, app.heartbeat.value.sample?.listenerGeneration)
                assertNull(app.heartbeat.value.sample?.confirmation)
            } finally {
                release.countDown()
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun replacingBindingCancelsInFlightHeartbeatEvenIfDeviceIdIsReused() {
        MockWebServer().use { server ->
            setNotificationAccess(true)
            connectListener()
            val first = session.copy(base = server.url("/").toString(), token = "old-session")
            setState(MonitorState(loaded = true, session = first))
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            enqueueHeartbeat(server)
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertEquals("Bearer old-session", takeHeartbeatWithoutMain(server))
                val second = MonitorState(loaded = true, session = first.copy(token = "new-session"))
                setState(second)
                assertEquals("Bearer new-session", takeHeartbeatWithoutMain(server))
                awaitBackground { app.heartbeat.value.sample?.binding === second.binding }
                val history = runBlocking { app.connectionDiagnostics.snapshot() }!!.text
                assertTrue(history.indexOf("event=HEARTBEAT_CANCELLED") in 1 until history.lastIndexOf("event=HEARTBEAT_STARTED"))
                assertEquals(HeartbeatHealth.CONFIRMED, app.heartbeat.value.sample?.health)
                assertEquals(2, server.requestCount)
            } finally {
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun unauthorizedHeartbeatStopsImmediatelyBeforeMainCanForgetTheBinding() {
        MockWebServer().use { server ->
            setNotificationAccess(true)
            connectListener()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString())))
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"DEVICE_UNAUTHORIZED"}}"""))
            ReflectionHelpers.callInstanceMethod<Unit>(app, "startHeartbeatWriter")
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                takeHeartbeatWithoutMain(server)
                awaitBackground { app.heartbeat.value.sample?.health == HeartbeatHealth.REJECTED }
                assertNotNull(app.state.value.session)
                ShadowSystemClock.advanceBy(120, TimeUnit.SECONDS)
                app.wakeHeartbeat(HeartbeatTrigger.SCREEN_ON)
                app.wakeHeartbeat(HeartbeatTrigger.UPLOAD)
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                waitFor { app.state.value.session == null }
            } finally {
                service.destroy()
                app.database.close()
            }
        }
    }

    @Test fun legacyQQReceiptRejectedWith400LeavesTheUploadQueue() {
        MockWebServer().use { server ->
            server.start()
            setState(MonitorState(loaded = true, session = session.copy(base = server.url("/").toString())))
            setNotificationAccess(false)
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"code":"VALIDATION_ERROR"}}"""))
            val dao = app.database.dao()
            val payload = """{"channel":"qqpay","amount_cents":100}"""
            runBlocking { dao.insertReceipt(Receipt("legacy-qq", session.deviceId, "qqpay", 100, 0, payload)) }
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertEquals("/api/v1/device/receipts", nextRequestPath(server))
                waitFor { runBlocking { dao.recent(session.deviceId).first().single().status == FAILED } }
                runBlocking {
                    val receipt = dao.recent(session.deviceId).first().single()
                    assertEquals("VALIDATION_ERROR", receipt.detail)
                    assertEquals(0, receipt.attempts)
                    assertEquals(0, dao.pending(session.deviceId).first())
                    assertNull(dao.nextRetry(session.deviceId))
                    assertNull(dao.next(session.deviceId, Long.MAX_VALUE))
                }
                assertEquals(1, server.requestCount)
            } finally {
                service.destroy()
                app.database.close()
            }
        }
    }

    private fun setState(state: MonitorState) {
        ReflectionHelpers.callInstanceMethod<Unit>(app, "publishState", ClassParameter.from(MonitorState::class.java, state))
    }

    private fun setNotificationAccess(enabled: Boolean) {
        shadowOf(app.getSystemService(NotificationManager::class.java))
            .setNotificationListenerAccessGranted(paymentListener(app), enabled)
    }

    private fun connectListener(): Any = Any().also {
        app.listener.created(it)
        app.listener.connected(it)
    }

    private fun enqueueHeartbeat(server: MockWebServer) = server.enqueue(heartbeatResponse())

    private fun heartbeatResponse() = MockResponse().setBody("""{"data":{"server_time":"2026-11-28T08:00:00Z",
        "heartbeat_interval_seconds":30,"online":true,"merchant_banned":false}}""")

    private fun takeHeartbeatWithoutMain(server: MockWebServer): String? {
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/api/v1/device/heartbeat", request.path)
        return request.getHeader("Authorization")
    }

    private fun awaitBackground(condition: () -> Boolean) {
        repeat(1_000) {
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Background condition did not become true")
    }

    private fun nextRequestPath(server: MockWebServer): String? {
        var path: String? = null
        waitFor {
            path = server.takeRequest(20, TimeUnit.MILLISECONDS)?.path
            path != null
        }
        return path
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.yield()
        } while (System.nanoTime() < deadline)
        fail("Condition did not become true before timeout")
    }
}

@Implements(MonitorApp::class)
class ShadowMonitorAppStartup : ShadowApplication() {
    // The fixture supplies credential state without opening the vault or scheduling retention work.
    @Implementation fun onCreate() = Unit
}
