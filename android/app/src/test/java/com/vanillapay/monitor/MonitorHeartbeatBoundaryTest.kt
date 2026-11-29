package com.vanillapay.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.room.Room
import com.vanillapay.monitor.parse.Channel
import com.vanillapay.monitor.parse.PaymentNotice
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(application = MonitorApp::class, sdk = [35], shadows = [ShadowMonitorAppStartup::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MonitorHeartbeatBoundaryTest {
    private lateinit var app: MonitorApp
    private lateinit var vault: CredentialVault
    private val writes = AtomicInteger()
    private val boot = 7
    private val credential = Credential("https://example.test/", "device-a", "fixture", "Phone", 0, 30, 0, started = true)
    private val main get() = shadowOf(Looper.getMainLooper())
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val sessionLock get() = ReflectionHelpers.getField<Mutex>(app, "sessionLock")

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication() as MonitorApp
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, boot)
        vault = installTestVault(app) { writes.incrementAndGet() }
        runBlocking { vault.clear() }
        shadowOf(manager).setNotificationListenerAccessGranted(paymentListener(app), true)
    }

    @After fun tearDown() {
        app.scope.cancel()
        val database = ReflectionHelpers.getField<Lazy<MonitorDatabase>>(app, "database\$delegate")
        if (database.isInitialized()) database.value.close()
    }

    @Test fun reconnectsAt19And68DoNotProduceTheOld0_19_49_68_98Cadence() {
        MockWebServer().use { server ->
            setState(credential.copy(base = server.url("/").toString()))
            val listener = connect()
            val starts = LinkedBlockingQueue<Long>()
            val zero = SystemClock.elapsedRealtime()
            installClient(object : EventListener() {
                override fun callStart(call: Call) { starts.add(SystemClock.elapsedRealtime() - zero) }
            })
            repeat(4) { server.enqueue(response()) }
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                val actual = mutableListOf<Long>()
                fun expectRequest() {
                    val startedAt = requireNotNull(starts.poll(5, TimeUnit.SECONDS))
                    actual.add(startedAt / 1_000)
                    assertEquals("/api/v1/device/heartbeat", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                    waitFor { app.heartbeat.value.sample?.confirmation?.startedAt == zero + startedAt }
                }
                fun reconnect() {
                    app.listener.disconnected(listener)
                    app.listener.connected(listener)
                    assertNull(starts.poll(250, TimeUnit.MILLISECONDS))
                }
                expectRequest() // 0
                advance(19)
                reconnect()
                advance(11)
                expectRequest() // 30
                advance(19) // 49 was an erroneous send in the previous cadence
                app.wakeHeartbeat(HeartbeatTrigger.FOREGROUND)
                assertNull(starts.poll(250, TimeUnit.MILLISECONDS))
                advance(11)
                expectRequest() // 60
                advance(8)
                reconnect() // 68
                advance(22)
                expectRequest() // 90
                advance(8) // 98 was another erroneous send
                app.wakeHeartbeat(HeartbeatTrigger.UPLOAD)
                assertNull(starts.poll(250, TimeUnit.MILLISECONDS))
                assertEquals(listOf(0L, 30L, 60L, 90L), actual)
                println("Android heartbeat recovery arrivals: ${actual.joinToString(",")}")
            } finally {
                service.destroy()
            }
        }
    }

    @Test fun sameBindingKeepsItsDeadlineAcrossServiceReplacementAndFloorsShortServerIntervals() {
        MockWebServer().use { server ->
            setState(credential.copy(base = server.url("/").toString()))
            connect()
            server.enqueue(response(interval = 1))
            server.enqueue(response(interval = 1))
            val first = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertEquals("/api/v1/device/heartbeat", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                waitFor { app.heartbeat.value.sample?.health == HeartbeatHealth.CONFIRMED }
                advance(10)
            } finally {
                first.destroy()
            }
            val second = Robolectric.buildService(MonitorService::class.java).create()
            try {
                advance(9)
                app.wakeHeartbeat(HeartbeatTrigger.FOREGROUND)
                assertNull(server.takeRequest(250, TimeUnit.MILLISECONDS))
                advance(1)
                app.wakeHeartbeat(HeartbeatTrigger.FOREGROUND)
                assertEquals("/api/v1/device/heartbeat", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            } finally {
                second.destroy()
            }
        }
    }

    @Test fun oldBindingCannotReachCallStartAfterPreparingToEnqueue() {
        MockWebServer().use { server ->
            val first = credential.copy(base = server.url("/").toString(), token = "first")
            setState(first)
            val listener = connect()
            val prepared = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val starts = LinkedBlockingQueue<String>()
            pauseAtEnqueueBoundary(prepared, resume, object : EventListener() {
                override fun callStart(call: Call) { starts.add(requireNotNull(call.request().header("Authorization"))) }
            })
            server.enqueue(response())
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertTrue(prepared.await(5, TimeUnit.SECONDS))
                assertTrue(starts.isEmpty())
                app.listener.disconnected(listener)
                setState(first.copy(token = "second"))
                app.listener.connected(listener)
                resume.countDown()
                assertEquals("Bearer second", starts.poll(5, TimeUnit.SECONDS))
                assertEquals("Bearer second", server.takeRequest(5, TimeUnit.SECONDS)?.getHeader("Authorization"))
                assertNull(starts.poll(250, TimeUnit.MILLISECONDS))
            } finally {
                resume.countDown()
                service.destroy()
            }
        }
    }

    @Test fun destroyedOwnerCannotReachCallStartAfterPreparingToEnqueue() {
        MockWebServer().use { server ->
            setState(credential.copy(base = server.url("/").toString()))
            connect()
            val prepared = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val started = CountDownLatch(1)
            pauseAtEnqueueBoundary(prepared, resume, object : EventListener() {
                override fun callStart(call: Call) { started.countDown() }
            })
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertTrue(prepared.await(5, TimeUnit.SECONDS))
            } finally {
                service.destroy()
                resume.countDown()
            }
            assertFalse(started.await(300, TimeUnit.MILLISECONDS))
        }
    }

    @Test fun revokedListenerGenerationCannotReachCallStartAfterPreparingToEnqueue() {
        MockWebServer().use { server ->
            setState(credential.copy(base = server.url("/").toString()))
            connect()
            val prepared = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val started = CountDownLatch(1)
            pauseAtEnqueueBoundary(prepared, resume, object : EventListener() {
                override fun callStart(call: Call) { started.countDown() }
            })
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertTrue(prepared.await(5, TimeUnit.SECONDS))
                shadowOf(manager).setNotificationListenerAccessGranted(paymentListener(app), false)
                assertFalse(app.listener.refresh().authorized == true)
                resume.countDown()
                assertFalse(started.await(300, TimeUnit.MILLISECONDS))
            } finally {
                resume.countDown()
                service.destroy()
            }
        }
    }

    @Test fun pendingCalibrationUsesNewestSuccessAfterObtainingSessionLock() = withWriter { owner, binding, generation ->
        val now = ClockAnchor.now()
        assertTrue(sessionLock.tryLock())
        try {
            deliverAnswer(owner, binding, generation, 1, 60_000, now, banned = true)
            main.idle() // The writer waits for sessionLock.
            deliverAnswer(owner, binding, generation, 2, 400, now)
        } finally {
            sessionLock.unlock()
        }
        main.idle()
        assertEquals(400L, capturedOffset(now))
        assertEquals(400L, runBlocking { vault.load() }?.calibration?.offsetMillis)
        assertFalse(app.state.value.banned)
    }

    @Test fun newerFailureDiscardsUnappliedCalibrationEvenOnTheSameListener() = withWriter { owner, binding, generation ->
        val now = ClockAnchor.now()
        assertTrue(sessionLock.tryLock())
        try {
            deliverAnswer(owner, binding, generation, 1, 60_000, now, banned = true)
            main.idle()
            val failed = HeartbeatSample(binding, generation, HeartbeatHealth.FAILED, null, 2)
            assertTrue(app.publishHeartbeat(owner, failed, null))
        } finally {
            sessionLock.unlock()
        }
        main.idle()
        assertEquals(0L, capturedOffset(now))
        assertNull(runBlocking { vault.load() })
        assertFalse(app.state.value.banned)
    }

    @Test fun listenerGenerationChangeDiscardsPendingCalibrationButStillCapturesDeliveredReceipt() =
        withWriter { owner, binding, generation ->
            val now = ClockAnchor.now()
            assertTrue(sessionLock.tryLock())
            try {
                deliverAnswer(owner, binding, generation, 1, 60_000, now, banned = true)
                main.idle()
                app.listener.disconnected(requireNotNull(app.listener.state.value.instance))
                connect()
            } finally {
                sessionLock.unlock()
            }
            main.idle()
            assertEquals(0L, capturedOffset(now))
            assertNull(runBlocking { vault.load() })
            assertFalse(app.state.value.banned)
        }

    @Test fun correctedWallClockRejectsPendingSampleAndInvalidatesAlreadyAppliedOffsetAtDelivery() =
        withWriter { owner, binding, generation ->
            val corrected = ClockAnchor.now()
            val beforeCorrection = corrected.copy(wall = corrected.wall - 60_000)
            assertTrue(sessionLock.tryLock())
            try {
                deliverAnswer(owner, binding, generation, 1, 60_000, beforeCorrection)
                main.idle()
            } finally {
                sessionLock.unlock()
            }
            main.idle()
            assertEquals(0L, capturedOffset(corrected, "corrected-pending"))
            assertNull(runBlocking { vault.load() })

            // An older calibration remains eligible when the clock basis is stable.
            advance(95)
            val stable = ClockAnchor.now()
            val older = ClockAnchor(stable.wall - 95_000, stable.elapsed - 95_000)
            deliverAnswer(owner, binding, generation, 2, 400, older)
            main.idle()
            assertEquals(400L, capturedOffset(stable, "stable"))
            assertEquals(0L, capturedOffset(stable.copy(wall = stable.wall + 60_000), "corrected-delivery"))
        }

    @Test fun legacyOffsetCorrectsFirstQueuedReceiptAndAnchorsSubsequentWallClockChecks() {
        val legacy = JSONObject("""{"base":"https://example.test/","id":"device-a","token":"fixture",
            "name":"Phone","bound_at":0,"interval":30,"offset":-60000,"started":true}""")
        restore(decodeCredential(legacy))
        assertNull(app.heartbeat.value.sample)
        assertFalse(app.listener.state.value.connected)
        val now = ClockAnchor.now()
        assertEquals(-60_000L, capturedOffset(now, "legacy-first"))
        assertEquals(0L, capturedOffset(now.copy(wall = now.wall + 60_000), "legacy-corrected"))
    }

    @Test fun anchoredOffsetSurvivesVaultRoundTripAndCorrectsFirstReceiptBeforeHeartbeat() {
        advance(120)
        val now = ClockAnchor.now()
        val measured = ClockCalibration(-60_000, ClockAnchor(now.wall - 120_000, now.elapsed - 120_000))
        val saved = runBlocking {
            vault.save(credential, measured, boot)
            requireNotNull(vault.load())
        }
        assertEquals(measured, saved.calibration)
        assertEquals(boot, saved.bootCount)
        restore(saved)
        assertNull(app.heartbeat.value.sample)
        assertFalse(app.listener.state.value.connected)
        assertEquals(-60_000L, capturedOffset(ClockAnchor.now(), "anchored-first"))
    }

    @Test fun anchoredOffsetRejectsWallJumpRebootAndUnverifiableClockWithoutDroppingReceipts() {
        val now = ClockAnchor.now()
        val measured = ClockCalibration(-60_000, now)
        val cases = listOf(
            encodeCredential(credential, measured.copy(anchor = now.copy(wall = now.wall - 60_000)), boot),
            encodeCredential(credential, measured, boot - 1),
            encodeCredential(credential, measured.copy(anchor = ClockAnchor(now.wall + 500, now.elapsed + 500)), boot),
            encodeCredential(credential, measured, null),
            encodeCredential(credential, measured, boot).apply { remove("offset_elapsed") },
        )
        cases.forEachIndexed { index, json ->
            restore(decodeCredential(JSONObject(json.toString())))
            assertEquals(0L, capturedOffset(now, "invalid-anchor-$index"))
        }
    }

    @Test fun completedCalibrationSurvivesHttpFailureAndDisconnectWithoutWritingSimilarSamples() =
        withWriter { owner, binding, generation ->
            val now = ClockAnchor.now()
            deliverAnswer(owner, binding, generation, 1, -60_000, now)
            assertEquals(-60_000L, capturedOffset(now, "confirmed"))
            assertEquals(1, writes.get())
            deliverAnswer(owner, binding, generation, 2, -59_850, now)
            assertEquals(-59_850L, capturedOffset(now, "refined"))
            assertEquals(1, writes.get())
            assertTrue(app.publishHeartbeat(owner, HeartbeatSample(binding, generation, HeartbeatHealth.FAILED, null, 3), null))
            app.listener.disconnected(requireNotNull(app.listener.state.value.instance))
            assertEquals(-59_850L, capturedOffset(now, "disconnected"))
            val saved = runBlocking { requireNotNull(vault.load()) }
            assertEquals(-60_000L, saved.calibration?.offsetMillis)
            assertEquals(1, writes.get())
            restore(saved)
            assertEquals(-60_000L, capturedOffset(now, "cold-after-failure"))
        }

    @Test fun oldCalibrationWriteCannotOverwriteReplacementBindingWithSameDeviceId() =
        withWriter { owner, binding, generation ->
            MockWebServer().use { server ->
                val sealing = CountDownLatch(1)
                val release = CountDownLatch(1)
                vault = installTestVault(app) {
                    sealing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                val now = ClockAnchor.now()
                server.enqueue(MockResponse().setBody("""{"data":{"device_id":"device-a","device_token":"replacement",
                    "server_time":"${Instant.ofEpochMilli(now.wall)}","heartbeat_interval_seconds":30}}"""))
                deliverAnswer(owner, binding, generation, 1, -60_000, now)
                try {
                    waitFor { sealing.count == 0L }
                    val replace = app.scope.launch {
                        app.forgetBinding(binding)
                        app.bind(server.url("/").toString(), "000000000000", "Replacement")
                    }
                    main.idle()
                    assertSame(binding, app.state.value.activeBinding)
                    assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
                    release.countDown()
                    waitFor { replace.isCompleted && app.state.value.session?.token == "replacement" }
                    val saved = runBlocking { requireNotNull(vault.load()) }
                    assertEquals("replacement", saved.session.token)
                    assertTrue(requireNotNull(saved.calibration).offsetMillis in -1_000L..1_000L)
                } finally {
                    release.countDown()
                }
            }
        }

    @Test fun blockedRoomReadsDoNotDelayColdRebindOrHeartbeatExpiryNotification() {
        MockWebServer().use { server ->
            setState(credential.copy(base = server.url("/").toString()))
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val executor = Executors.newSingleThreadExecutor()
            val release = CountDownLatch(1)
            val querySubmitted = CountDownLatch(1)
            executor.execute { release.await() }
            val blockedQueries = Executor { task ->
                querySubmitted.countDown()
                executor.execute(task)
            }
            val database = Room.inMemoryDatabaseBuilder(app, MonitorDatabase::class.java)
                .setQueryExecutor(blockedQueries).build()
            ReflectionHelpers.setField(app, "database\$delegate", lazyOf(database))
            server.enqueue(response())
            server.enqueue(MockResponse().setResponseCode(503))
            val service = Robolectric.buildService(MonitorService::class.java).create()
            try {
                assertTrue(querySubmitted.await(5, TimeUnit.SECONDS))
                main.idleFor(Duration.ofSeconds(2))
                assertFalse(history().contains("event=LISTENER_REBIND_"))
                main.idleFor(Duration.ofSeconds(2))
                assertTrue(history().contains("event=LISTENER_REBIND_"))
                assertTrue(notificationBody().contains("通知监听未连接"))

                connect()
                assertEquals("/api/v1/device/heartbeat", server.takeRequest(5, TimeUnit.SECONDS)?.path)
                waitFor { notificationBody().contains("最近确认心跳") }
                assertFalse(notificationBody().contains("心跳已过期"))
                main.idleFor(Duration.ofSeconds(90))
                waitFor { notificationBody().contains("心跳已过期") }
                assertTrue(notificationBody().contains("最近确认心跳"))
                assertFalse(notificationBody().contains("今日已上报"))
                assertEquals(1L, release.count)
            } finally {
                service.destroy()
                release.countDown()
                executor.shutdown()
            }
        }
    }

    private fun setState(session: Credential): Any {
        val state = MonitorState(loaded = true, session = session)
        ReflectionHelpers.callInstanceMethod<Unit>(app, "publishState", ClassParameter.from(MonitorState::class.java, state))
        return state.binding
    }

    private fun connect(): Any = Any().also {
        app.listener.created(it)
        app.listener.connected(it)
    }

    private fun installClient(listener: EventListener, beforeEnqueue: (Call) -> Unit = {}) {
        val client = OkHttpClient.Builder().eventListenerFactory { call ->
            beforeEnqueue(call)
            listener
        }.build()
        ReflectionHelpers.setField(app, "api", DeviceApi(client))
    }

    private fun pauseAtEnqueueBoundary(prepared: CountDownLatch, resume: CountDownLatch, listener: EventListener) {
        val scheduler = AtomicReference<Thread?>()
        val first = AtomicBoolean(true)
        installClient(listener) { if (first.getAndSet(false)) scheduler.set(Thread.currentThread()) }
        val access = ReflectionHelpers.getField<() -> Boolean>(app.listener, "access")
        val gatedAccess: () -> Boolean = {
            // After the Call exists, pause the scheduler's final grant refresh just before the submission lock.
            if (scheduler.compareAndSet(Thread.currentThread(), null)) {
                prepared.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            access()
        }
        ReflectionHelpers.setField(app.listener, "access", gatedAccess)
    }

    private fun response(interval: Int = 30): MockResponse = MockResponse().setBody(
        """{"data":{"server_time":"${Instant.ofEpochMilli(System.currentTimeMillis())}",
           "heartbeat_interval_seconds":$interval,"online":true,"merchant_banned":false}}""",
    )

    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(seconds, TimeUnit.SECONDS)

    private fun withWriter(block: (MonitorHeartbeat, Any, Long) -> Unit) {
        val binding = setState(credential)
        connect()
        val generation = app.listener.state.value.generation
        val owner = MonitorHeartbeat(app)
        app.attachHeartbeat(owner)
        ReflectionHelpers.callInstanceMethod<Unit>(app, "startHeartbeatWriter")
        try {
            block(owner, binding, generation)
        } finally {
            app.detachHeartbeat(owner)
            owner.close()
        }
    }

    private fun deliverAnswer(
        owner: MonitorHeartbeat, binding: Any, generation: Long, attempt: Long,
        offset: Long, anchor: ClockAnchor, banned: Boolean = false,
    ) {
        val sample = HeartbeatSample(binding, generation, HeartbeatHealth.CONFIRMED,
            HeartbeatConfirmation(anchor.elapsed, anchor.wall), attempt)
        val answer = Heartbeat(ClockCalibration(offset, anchor), 30, online = true, banned = banned)
        assertTrue(app.publishHeartbeat(owner, sample, HeartbeatCommit(owner, sample, answer, anchor.elapsed)))
    }

    private fun restore(saved: StoredCredential) {
        ReflectionHelpers.callInstanceMethod<Unit>(app, "restoreCredential", ClassParameter.from(StoredCredential::class.java, saved))
    }

    private fun capturedOffset(clock: ClockAnchor, key: String = "notice"): Long {
        waitFor {
            if (!sessionLock.tryLock()) false else {
                sessionLock.unlock()
                true
            }
        }
        return runBlocking {
            val dao = app.database.dao()
            val existing = dao.recent(credential.deviceId).first().mapTo(mutableSetOf()) { it.eventId }
            val notice = PaymentNotice(key, Channel.WeChat.packageName, clock.wall, clock.wall,
                "微信支付", "微信支付收款0.01元")
            assertTrue(app.capture(notice, credential.deviceId, clock))
            val receipt = dao.recent(credential.deviceId).first().single { it.eventId !in existing }
            assertEquals(Instant.ofEpochMilli(receipt.occurredAt).toString(), JSONObject(receipt.payload).getString("occurred_at"))
            receipt.occurredAt - clock.wall
        }
    }

    private fun notificationBody() = manager.activeNotifications.singleOrNull()?.notification?.extras
        ?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()

    private fun history() = runBlocking { requireNotNull(app.connectionDiagnostics.snapshot()).text }

    private fun waitFor(condition: () -> Boolean) {
        repeat(1_000) {
            main.idle()
            if (condition()) return
            Thread.sleep(5)
        }
        fail("Condition did not become true")
    }
}

internal fun installTestVault(app: MonitorApp, beforeSeal: () -> Unit = {}): CredentialVault {
    val key = SecretKeySpec(ByteArray(32), "AES")
    val vault = CredentialVault(app) { create ->
        if (create) beforeSeal()
        key
    }
    ReflectionHelpers.setField(app, "vault\$delegate", lazyOf(vault))
    return vault
}
