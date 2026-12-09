package top.jwyihao.ledgercapture.notification

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class PaymentCaptureAccess(private val context: Context) {
    data class Status(val enabled: Boolean, val granted: Boolean, val connected: Boolean)

    private val prefs = context.getSharedPreferences("payment_notification_consent", Context.MODE_PRIVATE)
    private val component = ComponentName(context, PaymentNotificationListenerService::class.java)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val current = MutableStateFlow(readStatus(false))
    val status = current.asStateFlow()
    private var lastRebindMs: Long? = null

    private fun readStatus(connected: Boolean): Status {
        val enabled = prefs.getLong(ENABLED_SINCE, 0) > 0
        val granted = notificationManager.isNotificationListenerAccessGranted(component)
        return Status(enabled, granted, enabled && granted && connected)
    }

    @Synchronized
    fun refresh(): Status = readStatus(current.value.connected).also { current.value = it }

    fun canTransfer(): Boolean = refresh().let { it.enabled && it.granted }

    fun canCapture(postedAtMs: Long): Boolean = refresh().connected &&
        postedAtMs >= prefs.getLong(ENABLED_SINCE, Long.MAX_VALUE)

    fun setEnabled(enabled: Boolean) {
        prefs.edit { putLong(ENABLED_SINCE, if (enabled) System.currentTimeMillis() else 0) }
        refresh()
        if (enabled) requestReconnect(force = true)
    }

    @Synchronized
    fun onListenerConnectionChanged(connected: Boolean) {
        current.value = readStatus(connected)
    }

    @Synchronized
    fun requestReconnect(force: Boolean = false) {
        val state = refresh()
        if (!state.enabled || !state.granted || state.connected) return
        val now = SystemClock.elapsedRealtime()
        val previous = lastRebindMs
        if (!force && previous != null && now - previous < 30_000) return
        lastRebindMs = now
        NotificationListenerService.requestRebind(component)
    }

    fun isBackgroundRestricted(): Boolean = context.getSystemService(ActivityManager::class.java).isBackgroundRestricted

    fun ignoresBatteryOptimization(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    private companion object {
        const val ENABLED_SINCE = "enabled_since_ms"
    }
}
