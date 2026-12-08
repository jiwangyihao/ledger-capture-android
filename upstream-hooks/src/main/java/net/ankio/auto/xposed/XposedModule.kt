package net.ankio.auto.xposed

import net.ankio.auto.xposed.core.api.HookerManifest
import net.ankio.auto.xposed.hooks.alipay.AliPayHooker
import net.ankio.auto.xposed.hooks.android.AndroidHooker
import net.ankio.auto.xposed.hooks.self.SelfActiveHooker
import net.ankio.auto.xposed.hooks.sms.SmsHooker
import net.ankio.auto.xposed.hooks.wechat.WechatHooker

/**
 * Registers only the lossless raw capture hook manifests from upstream AutoAccounting:
 * - android (system notifications)
 * - com.android.phone (SMS)
 * - com.tencent.mm (WeChat WCDB / transfers / red packets / webview)
 * - com.eg.android.AlipayGphone (Alipay SyncMessage / MessageBox / WebView)
 * - top.jwyihao.ledgercapture (self activation check)
 */
object XposedModule {
    fun get(): MutableList<HookerManifest> {
        return mutableListOf(
            AndroidHooker(),
            SelfActiveHooker(),
            WechatHooker(),
            AliPayHooker(),
            SmsHooker(),
        )
    }

    /** Hooked by SelfActiveHooker to return true when LSPosed is active. */
    fun active(): Boolean = false
}
