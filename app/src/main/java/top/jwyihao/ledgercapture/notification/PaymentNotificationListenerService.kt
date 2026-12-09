package top.jwyihao.ledgercapture.notification

import android.app.Notification
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.crypto.WireEnvelopeCrypto
import top.jwyihao.ledgercapture.upload.UploadEventsWorker

class PaymentNotificationListenerService : NotificationListenerService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var consentWatch: Job? = null
    private val app get() = application as LedgerCaptureApp

    override fun onListenerConnected() {
        val access = app.captureAccess
        access.onListenerConnectionChanged(true)
        if (!access.canTransfer()) {
            requestUnbind()
            return
        }
        UploadEventsWorker.enqueueImmediate(this)
        consentWatch?.cancel()
        consentWatch = scope.launch {
            access.status.collect { state ->
                if (!state.enabled || !state.granted) {
                    app.uploader.cancelRequests()
                    requestUnbind()
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        app.captureAccess.onListenerConnectionChanged(false)
        consentWatch?.cancel()
        if (!app.captureAccess.canTransfer()) app.uploader.cancelRequests()
        scope.launch {
            delay(5_000)
            app.captureAccess.requestReconnect()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        if (!app.captureAccess.canCapture(sbn.postTime) || sbn.user != Process.myUserHandle()) return
        val signer = walletSigner(sbn.packageName) ?: return
        if (!packageManager.hasSigningCertificate(sbn.packageName, signer, PackageManager.CERT_INPUT_SHA256)) return
        val ranking = Ranking()
        if (!rankingMap.getRanking(sbn.key, ranking)) return
        val notice = parseVisibleNotification(sbn, ranking) ?: return
        val postedInstanceMs = sbn.notification.`when`.takeIf { it in 1..sbn.postTime } ?: sbn.postTime
        scope.launch {
            if (app.captureAccess.canCapture(sbn.postTime)) {
                app.repository.enqueuePayment(notice, sbn.key, postedInstanceMs, app.configStore.getOrCreateDeviceId())
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        app.captureAccess.onListenerConnectionChanged(false)
        if (!app.captureAccess.canTransfer()) app.uploader.cancelRequests()
        super.onDestroy()
    }

    companion object {
        private val financeChannels = setOf("支付通知", "付款通知", "收付款通知", "交易通知", "交易提醒", "资金变动提醒", "支付宝交易通知")
        private val financeCategories = setOf(Notification.CATEGORY_STATUS, Notification.CATEGORY_EVENT)

        internal fun parseVisibleNotification(sbn: StatusBarNotification, ranking: Ranking): PaymentNotice? {
            val notification = sbn.notification
            if (sbn.isOngoing || notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
            if (Build.VERSION.SDK_INT >= 30 && ranking.isConversation) return null
            if (notification.shortcutId != null || notification.category == Notification.CATEGORY_MESSAGE) return null
            val channel = ranking.channel ?: return null
            if (channel.name?.toString() !in financeChannels && notification.category !in financeCategories) return null
            val extras = notification.extras ?: return null
            // Message metadata is checked before any display text is read.
            if (extras.containsKey(Notification.EXTRA_MESSAGES) || extras.containsKey(Notification.EXTRA_PEOPLE_LIST) ||
                extras.containsKey(Notification.EXTRA_PEOPLE) || notification.actions?.any { !it.remoteInputs.isNullOrEmpty() } == true
            ) return null
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return null
            val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString() ?: return null
            return PaymentNoticeParser.parse(sbn.packageName, title, text, sbn.postTime)
        }

        internal fun walletSigner(packageName: String): ByteArray? = when (packageName) {
            PaymentNoticeParser.WECHAT -> WECHAT_PUBLISHER
            PaymentNoticeParser.ALIPAY -> ALIPAY_PUBLISHER
            else -> null
        }

        private val WECHAT_PUBLISHER = WireEnvelopeCrypto.hexToBytes("0fe4ff85c215918396dadc7cd8ce6963339af33d37751a56e54c7206b63a3c7c")
        private val ALIPAY_PUBLISHER = WireEnvelopeCrypto.hexToBytes("389b49f7832f53e9017923220aa85e14dfaa4886ecd7428818bf339543cf498a")
    }
}
