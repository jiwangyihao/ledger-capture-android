package net.ankio.auto.xposed.core.utils

import com.google.gson.JsonObject
import net.ankio.auto.http.api.JsAPI
import net.ankio.auto.xposed.core.logger.XposedLogger
import org.ezbook.server.constant.DataType
import org.ezbook.server.tools.MD5HashTable

/**
 * Lossless replacement for upstream AnalysisUtils (applied via Gradle source-set exclusion,
 * requiring zero patches to vendor/AutoAccounting).
 *
 * Key differences from upstream:
 * - ZERO keyword whitelist / blacklist filtering (100% lossless capture)
 * - ZERO local JS classification or accounting rules
 * - Short 3-second exact burst guard only (prevents NotificationHooker double-hook duplicates
 *   without ever dropping legitimate consecutive transactions)
 */
object AnalysisUtils {
    private val burstDedup = MD5HashTable(3_000)

    fun resolveSource(appPackage: String, type: DataType): String {
        return when {
            appPackage == "com.android.phone" -> "sms"
            type == DataType.NOTICE -> "notification"
            else -> "auto_hook"
        }
    }

    fun analysisData(manifestAppPackage: String, type: DataType, data: String) {
        if (data.isBlank()) return
        CoroutineUtils.withIO {
            val capturedAtMs = System.currentTimeMillis()
            val burstKey = "$manifestAppPackage|$type|$data"
            val hash = MD5HashTable.md5(burstKey)
            if (burstDedup.contains(hash)) {
                XposedLogger.d("AnalysisUtils(lossless): burst duplicate skip pkg=$manifestAppPackage type=$type")
                return@withIO
            }
            burstDedup.put(burstKey)

            val source = resolveSource(manifestAppPackage, type)
            val meta = JsonObject().apply {
                addProperty("upstream_data_type", type.name)
                addProperty("upstream_hook_pkg", AppRuntime.manifest.packageName)
                addProperty("process_name", AppRuntime.name)
            }

            val result = JsAPI.submitRawEvent(
                source = source,
                appPackage = manifestAppPackage,
                rawPayload = data,
                capturedAtMs = capturedAtMs,
                metaJson = meta.toString(),
            )
            XposedLogger.i(
                "AnalysisUtils(lossless): delivered pkg=$manifestAppPackage source=$source ok=${result.ok} msg=${result.msg}"
            )
        }
    }
}
