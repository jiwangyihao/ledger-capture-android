package top.jwyihao.ledgercapture.notification

import android.app.NotificationManager
import android.content.ComponentName
import android.os.Looper
import android.provider.Settings
import android.widget.TextView
import com.google.android.material.materialswitch.MaterialSwitch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.R
import top.jwyihao.ledgercapture.ui.MainActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = LedgerCaptureApp::class)
class PaymentCaptureUiTest {
    @Test
    fun statusScreenShowsPausedDisconnectedConnectedAndRevokedStates() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val app = activity.application as LedgerCaptureApp
            val manager = shadowOf(activity.getSystemService(NotificationManager::class.java))
            val component = ComponentName(activity, PaymentNotificationListenerService::class.java)
            val listenerText = activity.findViewById<TextView>(R.id.tvListenerStatus)
            val capture = activity.findViewById<MaterialSwitch>(R.id.switchPaymentCapture)
            assertFalse(capture.isChecked)
            assertTrue(listenerText.text.contains("已暂停"))
            assertTrue(activity.findViewById<TextView>(R.id.tvPowerStatus).text.contains("电池优化"))

            capture.performClick()
            val permissionIntent = shadowOf(activity).nextStartedActivity
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS, permissionIntent.action)
            assertEquals(component.flattenToString(), permissionIntent.getStringExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME))
            manager.setNotificationListenerAccessGranted(component, true)
            controller.pause().resume()
            assertTrue(listenerText.text.contains("已断开"))
            assertTrue(activity.findViewById<TextView>(R.id.btnReconnect).isEnabled)

            app.captureAccess.onListenerConnectionChanged(true)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(listenerText.text.contains("已连接"))
            assertFalse(activity.findViewById<TextView>(R.id.btnReconnect).isEnabled)

            manager.setNotificationListenerAccessGranted(component, false)
            app.captureAccess.onListenerConnectionChanged(false)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(listenerText.text.contains("未授权"))
            assertFalse(activity.findViewById<TextView>(R.id.btnFlushNow).isEnabled)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
