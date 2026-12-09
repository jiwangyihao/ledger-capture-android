package top.jwyihao.ledgercapture.notification

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.os.Process
import android.service.notification.NotificationListenerService.Ranking
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import top.jwyihao.ledgercapture.notification.PaymentNotice.Direction

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PaymentNotificationTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val now = System.currentTimeMillis()

    @Test
    fun approvedWalletTemplatesKeepOnlyTheRequiredFields() {
        val notice = parse(PaymentNoticeParser.ALIPAY, "付款成功", "付款成功￥12.34\n商户：示例门店\n交易号：synthetic-order-1")!!
        assertEquals(Direction.EXPENSE, notice.direction)
        val payload = JsonParser.parseString(notice.payload()).asJsonObject
        assertEquals(setOf("direction", "amount_minor", "currency", "occurred_at_ms", "merchant", "transaction_id"), payload.keySet())
        assertEquals(1234L, payload["amount_minor"].asLong)
        assertEquals("CNY", payload["currency"].asString)
        assertEquals(now, payload["occurred_at_ms"].asLong)
        assertEquals("示例门店", payload["merchant"].asString)
        assertEquals("synthetic-order-1", payload["transaction_id"].asString)
        assertEquals(Direction.EXPENSE, parse(PaymentNoticeParser.WECHAT, "微信支付", "向 示例门店 付款 12.34 元")?.direction)
        assertEquals("示例门店", parse(PaymentNoticeParser.ALIPAY, "付款成功", "付款成功￥12.34 示例门店")?.merchant)
    }

    @Test
    fun ambiguousAndNonExpenseNoticesCannotBecomeExpenses() {
        val cases = mapOf(
            "向你付款 2.30 元" to Direction.INCOME,
            "向 你 付款 2.30 元" to Direction.INCOME,
            "退款成功￥2.30" to Direction.REFUND,
            "待支付￥2.30" to Direction.PENDING,
            "交易金额：￥2.30" to Direction.UNVERIFIED,
            "付款金额：￥2.30" to Direction.UNVERIFIED,
        )
        for ((body, direction) in cases) assertEquals(direction, parse(PaymentNoticeParser.WECHAT, "微信支付", body)?.direction)
        assertNull(parse(PaymentNoticeParser.WECHAT, "付款成功", "退款成功￥2.30"))
        assertNull(parse(PaymentNoticeParser.WECHAT, "微信支付", "微信支付验证码 123456，请勿转告他人"))
        assertNull(parse(PaymentNoticeParser.WECHAT, "微信支付", "付款成功￥1.234"))
        assertNull(parse(PaymentNoticeParser.WECHAT, "微信支付", "付款成功￥0"))
        assertNull(parse(PaymentNoticeParser.WECHAT, "微信支付", "付款成功￥11\n加群领取优惠"))
    }

    @Test
    fun conversationOrForeignAppWithIdenticalBodyCannotProducePayment() {
        val title = "微信支付"
        val body = "付款成功￥9.99"
        assertNull(parse("example.imposter", title, body))
        assertNull(parse(PaymentNoticeParser.WECHAT, "聊天联系人", body))
        assertNull(parse(PaymentNoticeParser.WECHAT, title, body, channel = "聊天消息"))
        assertNull(parse(PaymentNoticeParser.WECHAT, title, body, category = Notification.CATEGORY_MESSAGE))
        assertNull(parse(PaymentNoticeParser.WECHAT, title, body, conversation = true))
        assertNull(parse(PaymentNoticeParser.WECHAT, title, body, messageExtras = true))
    }

    @Test
    fun appConsentGrantAndLiveBindingAreIndependentlyRequired() {
        val access = PaymentCaptureAccess(context)
        val component = ComponentName(context, PaymentNotificationListenerService::class.java)
        val notificationManager = shadowOf(context.getSystemService(NotificationManager::class.java))
        notificationManager.setNotificationListenerAccessGranted(component, true)
        access.onListenerConnectionChanged(true)
        assertFalse(access.canTransfer())
        assertFalse(access.canCapture(Long.MAX_VALUE))
        access.setEnabled(true)
        assertTrue(access.canTransfer())
        assertFalse(access.canCapture(Long.MAX_VALUE))
        access.onListenerConnectionChanged(true)
        assertTrue(access.canCapture(Long.MAX_VALUE))
        assertFalse(access.canCapture(1L))
        access.onListenerConnectionChanged(false)
        assertFalse(access.refresh().connected)
        assertFalse(access.canCapture(Long.MAX_VALUE))
        assertTrue(access.canTransfer())
        notificationManager.setNotificationListenerAccessGranted(component, false)
        assertFalse(access.canTransfer())
        access.onListenerConnectionChanged(true)
        assertFalse(access.canCapture(Long.MAX_VALUE))
        access.setEnabled(false)
        notificationManager.setNotificationListenerAccessGranted(component, true)
        assertFalse(access.canTransfer())
    }

    private fun parse(
        packageName: String,
        title: String,
        body: String,
        channel: String = "支付通知",
        category: String? = null,
        conversation: Boolean = false,
        messageExtras: Boolean = false,
    ): PaymentNotice? {
        val notification = Notification.Builder(context, "test-channel")
            .setContentTitle(title).setContentText(body).setCategory(category).build()
        if (messageExtras) notification.extras.putParcelableArray(Notification.EXTRA_MESSAGES, emptyArray())
        val sbn = StatusBarNotification(packageName, packageName, 1, null, 1000, 0, 0, notification, Process.myUserHandle(), now)
        val ranking = Ranking()
        ReflectionHelpers.setField(ranking, "mChannel", NotificationChannel("test-channel", channel, NotificationManager.IMPORTANCE_DEFAULT))
        ReflectionHelpers.setField(ranking, "mIsConversation", conversation)
        return PaymentNotificationListenerService.parseVisibleNotification(sbn, ranking)
    }
}
