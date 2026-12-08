package top.jwyihao.ledgercapture.capture

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.jwyihao.ledgercapture.LedgerCaptureApp

/**
 * Quick Settings Tile: "抓取订单页"
 * One tap collapses the notification shade, captures the active order detail page
 * (UI tree JSON + optional <= 400KB WebP screenshot), and queues encrypted upload.
 */
class OrderCaptureTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        collapseNotificationShade()
        val app = application as? LedgerCaptureApp ?: return
        scope.launch {
            // Allow Quick Settings panel to finish collapsing so the order page regains window focus
            delay(480L)
            val outcome = app.orderPageGrabber.captureCurrentOrderPage(trigger = "qs_tile")
            withContext(Dispatchers.Main) {
                val msg = if (outcome.ok) {
                    val shotInfo = if (outcome.screenshotBytes > 0) {
                        " + 截屏 ${outcome.screenshotBytes / 1024}KB"
                    } else ""
                    "已抓取 ${outcome.appPackage}$shotInfo，已入加密队列"
                } else {
                    outcome.error ?: "抓取订单页失败"
                }
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun collapseNotificationShade() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val intent = Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
                val pi = PendingIntent.getBroadcast(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pi)
            } else {
                sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
