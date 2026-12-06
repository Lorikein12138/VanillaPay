package com.vanillapay.monitor

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ListenerSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun modernAndroidOpensComponentWithFullNameAsString() {
        val attempts = mutableListOf<Intent>()
        assertEquals(ListenerSettingsPage.ACCESS, launchListenerSettings(context) { attempts.add(it) })
        val detail = attempts.single()
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, detail.action)
        assertEquals("${context.packageName}/${PaymentNotificationListener::class.java.name}",
            detail.getStringExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME))
    }

    @Test
    fun olderAndroidOpensListenerListDirectly() {
        val app = context
        val currentSdk = Build.VERSION.SDK_INT
        try {
            for (sdk in listOf(26, 29)) {
                ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
                val attempts = mutableListOf<String?>()
                assertEquals(ListenerSettingsPage.ACCESS, launchListenerSettings(app) { attempts.add(it.action) })
                assertEquals(listOf(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), attempts)
            }
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", currentSdk)
        }
    }

    @Test
    fun missingDetailFallsBackToListenerList() {
        val attempts = mutableListOf<String?>()
        val page = launchListenerSettings(context) { intent ->
            attempts.add(intent.action)
            if (intent.action == Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS) throw ActivityNotFoundException()
        }
        assertEquals(ListenerSettingsPage.ACCESS, page)
        assertEquals(detailAndList, attempts)
    }

    @Test
    fun blockedListenerPagesFallBackToSystemSettingsOrReportUnavailable() {
        for (generalSettingsAvailable in listOf(true, false)) {
            val attempts = mutableListOf<String?>()
            val page = launchListenerSettings(context) { intent ->
                attempts.add(intent.action)
                if (intent.action != Settings.ACTION_SETTINGS || !generalSettingsAvailable) throw SecurityException()
            }
            assertEquals(if (generalSettingsAvailable) ListenerSettingsPage.SYSTEM else ListenerSettingsPage.UNAVAILABLE, page)
            assertEquals(detailAndList + Settings.ACTION_SETTINGS, attempts)
        }
    }

    @Test
    @Config(application = MonitorApp::class, shadows = [ShadowMonitorAppStartup::class])
    fun repeatedLaunchIsIgnoredUntilActivityResumes() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val activity = controller.get()
            val shadow = shadowOf(activity)
            activity.openAccess()
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, shadow.nextStartedActivity?.action)
            activity.openAccess()
            assertNull(shadow.nextStartedActivity)

            controller.pause().resume()
            activity.openAccess()
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, shadow.nextStartedActivity?.action)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private val detailAndList = listOf(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
}
