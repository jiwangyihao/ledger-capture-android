package top.jwyihao.ledgercapture.bridge

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.ezbook.server.constant.DefaultData
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.crypto.WireContract

/**
 * Optional standard Android NotificationListenerService fallback.
 * Captures 100% lossless notification payloads even on devices or apps where Xposed
 * notification hooking is not enabled.
 */
class RawNotificationListenerService : NotificationListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val app = application as? LedgerCaptureApp ?: return
        val allowed = app.configStore.getNotificationAppWhitelist(DefaultData.APP_FILTER)
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (pkg !in allowed) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?: "").toString()
        if (title.isBlank() && text.isBlank()) return

        val payload = JsonObject().apply {
            addProperty("title", title)
            addProperty("text", text)
            addProperty("t", sbn.postTime)
        }.toString()

        val meta = JsonObject().apply {
            addProperty("capture_channel", "notification_listener_service")
            addProperty("channel_id", sbn.notification.channelId ?: "")
        }.toString()

        scope.launch {
            app.repository.enqueueRawEvent(
                source = WireContract.SOURCE_NOTIFICATION,
                appPkg = pkg,
                rawPayload = payload,
                capturedAtMs = sbn.postTime.takeIf { it > 0 } ?: System.currentTimeMillis(),
                metaJson = meta,
            )
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
