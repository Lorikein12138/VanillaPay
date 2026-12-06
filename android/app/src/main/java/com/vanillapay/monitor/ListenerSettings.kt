package com.vanillapay.monitor

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings

internal enum class ListenerSettingsPage { ACCESS, SYSTEM, UNAVAILABLE }

internal fun launchListenerSettings(context: Context, start: (Intent) -> Unit): ListenerSettingsPage {
    fun tryStart(intent: Intent): Boolean = try {
        start(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }

    if (Build.VERSION.SDK_INT >= 30) {
        val detail = Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
            .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, paymentListener(context).flattenToString())
        if (tryStart(detail)) return ListenerSettingsPage.ACCESS
    }
    if (tryStart(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))) return ListenerSettingsPage.ACCESS
    return if (tryStart(Intent(Settings.ACTION_SETTINGS))) ListenerSettingsPage.SYSTEM else ListenerSettingsPage.UNAVAILABLE
}
