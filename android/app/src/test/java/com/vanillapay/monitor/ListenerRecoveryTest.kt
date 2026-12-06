package com.vanillapay.monitor

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "zh-rCN-w360dp-h900dp-notnight-mdpi")
class ListenerRecoveryTest {
    @get:Rule
    val compose = createComposeRule()

    private val time = Instant.parse("2026-12-06T00:00:00Z")
    private val session = Credential("https://pay.example.test/", "device", "", "Android", 0, 30, 0, true)
    private val waiting = MonitorConnection(access = true, connected = false, HeartbeatHealth.WAITING,
        HeartbeatConfirmation(3_000, time.toEpochMilli()))
    private val recover = "恢复通知监听"
    private val restore = "重新开启通知读取权限"

    @Test
    fun homeUsesListenerStateAndKeepsRecoveryVisibleAfterUnsuccessfulLaunch() {
        var connection by mutableStateOf(waiting)
        var page by mutableStateOf<ListenerSettingsPage?>(null)
        var attempts = 0
        compose.setContent {
            MonitorTheme(dark = false) {
                HomeScreen(MonitorState(true, session), connection, emptySet(), emptyList(), 0, 0, {}, {},
                    restoreAccess = { attempts++; page = ListenerSettingsPage.UNAVAILABLE }, listenerSettingsPage = page)
            }
        }

        compose.onNodeWithText("通知监听未连接").assertIsDisplayed()
        compose.onNodeWithText("关闭再开启", substring = true).assertIsDisplayed()
        compose.onNodeWithText("最近确认心跳", substring = true).assertIsDisplayed()
        compose.onNodeWithText("心跳已确认").assertDoesNotExist()
        compose.onNodeWithText(recover).assertIsDisplayed().performClick()
        compose.onNodeWithText("无法打开系统设置", substring = true).assertIsDisplayed()
        compose.onNodeWithText(recover).performClick()
        compose.runOnIdle { assertEquals(2, attempts) }

        compose.runOnIdle { connection = waiting.copy(access = false) }
        compose.onNodeWithText(recover).assertDoesNotExist()
        compose.onNodeWithText(restore).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(3, attempts)
            connection = waiting.copy(connected = true)
        }
        compose.onNodeWithText("监听已连接").assertIsDisplayed()
        compose.onNodeWithText("等待心跳").assertIsDisplayed()
        compose.onNodeWithText(recover).assertDoesNotExist()
        compose.onNodeWithText(restore).assertDoesNotExist()
        compose.runOnIdle { connection = connection.copy(heartbeat = HeartbeatHealth.CONFIRMED) }
        compose.onNodeWithText("心跳已确认").assertIsDisplayed()
    }

    @Test
    fun diagnosticsRecoveryIsIndependentOfLogsAndHiddenWhenUnstartedOrHeartbeatOnlyFails() {
        var connection by mutableStateOf(waiting)
        var monitoring by mutableStateOf(false)
        var attempts = 0
        compose.setContent {
            MonitorTheme(dark = false) {
                ConnectionDiagnosticsScreen(monitoring, connection, DiagnosticSnapshot(1, time, "log"),
                    loading = false, busy = true, message = null, back = {}, openAccess = { attempts++ },
                    export = {}, share = {}, clear = {})
            }
        }

        compose.onNodeWithText("未开始监听").assertIsDisplayed()
        compose.onNodeWithText(recover).assertDoesNotExist()
        compose.onNodeWithText(restore).assertDoesNotExist()

        compose.runOnIdle { monitoring = true }
        compose.onNodeWithText("导出日志文件").assertIsNotEnabled()
        compose.onNodeWithText(recover).assertIsDisplayed().performClick()
        compose.onNodeWithText("通知访问权限", substring = true).assertIsDisplayed()
        compose.runOnIdle { connection = waiting.copy(access = false) }
        compose.onNodeWithText(restore).assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(2, attempts)
            connection = waiting.copy(connected = true, heartbeat = HeartbeatHealth.EXPIRED)
        }
        compose.onNodeWithText("监听已连接").assertIsDisplayed()
        compose.onNodeWithText("心跳已过期").assertIsDisplayed()
        compose.onNodeWithText(recover).assertDoesNotExist()
        compose.onNodeWithText(restore).assertDoesNotExist()
    }
}
