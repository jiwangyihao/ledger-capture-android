package top.jwyihao.ledgercapture.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.jwyihao.ledgercapture.LedgerCaptureApp

/** System-only boot/update broadcasts load the host and restart the authorized companion. */
class CaptureWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val pending = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    (context.applicationContext as LedgerCaptureApp).automaticCapture.awaitStarted()
                } finally {
                    pending.finish()
                }
            }
        }
    }
}
