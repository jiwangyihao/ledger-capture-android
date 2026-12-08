package net.ankio.auto.http.api

import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import top.jwyihao.ledgercapture.bridge.HookBridgeContract

/**
 * Minimal SettingAPI shim for upstream hooks.
 * Queries the host app's ContentProvider if reachable; otherwise returns lossless defaults.
 */
object SettingAPI {
    private val defaultNotificationPackages: String by lazy {
        val base = DefaultData.APP_FILTER.split(",").filter { it.isNotBlank() }.toMutableSet()
        base.add("com.android.mms")
        base.add("com.google.android.apps.messaging")
        base.add("com.eg.android.AlipayGphone")
        base.add("com.tencent.mm")
        base.add("com.taobao.taobao")
        base.add("com.jingdong.app.mall")
        base.add("com.sankuai.meituan")
        base.add("com.sankuai.waimai")
        base.add("com.xunmeng.pinduoduo")
        base.add("me.ele")
        base.add("com.ss.android.ugc.aweme")
        base.joinToString(",")
    }

    suspend fun get(key: String, def: String = ""): String = withContext(Dispatchers.IO) {
        if (key == Setting.LOAD_SUCCESS) {
            return@withContext "false"
        }
        val fromProvider = queryHostSetting(key, def)
        if (!fromProvider.isNullOrEmpty()) {
            return@withContext fromProvider
        }
        when (key) {
            Setting.LISTENER_APP_LIST -> defaultNotificationPackages
            Setting.DATA_FILTER -> ""
            Setting.DATA_FILTER_BLACKLIST -> ""
            else -> def
        }
    }

    private fun queryHostSetting(key: String, def: String): String? {
        val ctx = JsAPI.resolveAnyContext() ?: return null
        return runCatching {
            val extras = Bundle().apply {
                putString(HookBridgeContract.EXTRA_SETTING_KEY, key)
                putString(HookBridgeContract.EXTRA_SETTING_DEFAULT, def)
            }
            val reply = ctx.contentResolver.call(
                Uri.parse(HookBridgeContract.PROVIDER_URI),
                HookBridgeContract.METHOD_GET_SETTING,
                null,
                extras,
            )
            reply?.getString(HookBridgeContract.EXTRA_SETTING_VALUE)
        }.getOrNull()
    }
}
