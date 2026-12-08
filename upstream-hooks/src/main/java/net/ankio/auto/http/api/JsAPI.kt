package net.ankio.auto.http.api

import android.app.AndroidAppHelper
import android.content.Context
import android.net.Uri
import android.os.Bundle
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.xposed.core.logger.XposedLogger
import net.ankio.auto.xposed.core.utils.AppRuntime
import org.ezbook.server.constant.DataType
import top.jwyihao.ledgercapture.bridge.HookBridgeContract
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lossless cross-process raw event bridge replacing upstream AutoAccounting's JsAPI.
 *
 * Delivery order from hooked target processes (android, com.android.phone, WeChat, Alipay):
 * 1. ContentProvider.call(content://top.jwyihao.ledgercapture.bridge) - auto-wakes host app.
 * 2. Fallback to loopback HTTP (127.0.0.1:52046) if Android 11+ package visibility restricts ContentProvider.
 */
object JsAPI {

    data class DeliveryResult(
        val ok: Boolean,
        val msg: String,
        val data: String? = null,
    )

    suspend fun analysis(type: DataType, data: String, app: String): DeliveryResult {
        val source = when {
            app == "com.android.phone" -> "sms"
            type == DataType.NOTICE -> "notification"
            else -> "auto_hook"
        }
        val meta = JsonObject().apply {
            addProperty("upstream_data_type", type.name)
        }.toString()
        return submitRawEvent(
            source = source,
            appPackage = app,
            rawPayload = data,
            capturedAtMs = System.currentTimeMillis(),
            metaJson = meta,
        )
    }

    suspend fun submitRawEvent(
        source: String,
        appPackage: String,
        rawPayload: String,
        capturedAtMs: Long,
        metaJson: String,
    ): DeliveryResult = withContext(Dispatchers.IO) {
        val providerResult = deliverViaContentProvider(
            source = source,
            appPackage = appPackage,
            rawPayload = rawPayload,
            capturedAtMs = capturedAtMs,
            metaJson = metaJson,
        )
        if (providerResult.ok) return@withContext providerResult

        val loopbackResult = deliverViaLoopbackHttp(
            source = source,
            appPackage = appPackage,
            rawPayload = rawPayload,
            capturedAtMs = capturedAtMs,
            metaJson = metaJson,
        )
        if (loopbackResult.ok) return@withContext loopbackResult

        DeliveryResult(
            ok = false,
            msg = "provider=(${providerResult.msg}); loopback=(${loopbackResult.msg})",
        )
    }

    internal fun resolveAnyContext(): Context? {
        AppRuntime.application?.let { return it }
        runCatching { AndroidAppHelper.currentApplication() }.getOrNull()?.let { return it }
        return runCatching {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val currentActivityThread = activityThreadClass
                .getDeclaredMethod("currentActivityThread")
                .invoke(null)
            activityThreadClass
                .getDeclaredMethod("getSystemContext")
                .invoke(currentActivityThread) as? Context
        }.getOrNull()
    }

    private fun deliverViaContentProvider(
        source: String,
        appPackage: String,
        rawPayload: String,
        capturedAtMs: Long,
        metaJson: String,
    ): DeliveryResult {
        val ctx = resolveAnyContext()
            ?: return DeliveryResult(false, "no context available")
        return runCatching {
            val extras = Bundle().apply {
                putString(HookBridgeContract.EXTRA_SOURCE, source)
                putString(HookBridgeContract.EXTRA_APP_PKG, appPackage)
                putString(HookBridgeContract.EXTRA_RAW_PAYLOAD, rawPayload)
                putLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, capturedAtMs)
                putString(HookBridgeContract.EXTRA_META_JSON, metaJson)
            }
            val reply = ctx.contentResolver.call(
                Uri.parse(HookBridgeContract.PROVIDER_URI),
                HookBridgeContract.METHOD_INGEST_RAW_EVENT,
                null,
                extras,
            )
            if (reply == null) {
                DeliveryResult(false, "provider returned null")
            } else {
                val ok = reply.getBoolean(HookBridgeContract.RESULT_OK, false)
                val hash = reply.getString(HookBridgeContract.RESULT_EVENT_HASH)
                val err = reply.getString(HookBridgeContract.RESULT_ERROR) ?: "ok"
                DeliveryResult(ok = ok, msg = if (ok) "provider:$hash" else err, data = hash)
            }
        }.getOrElse { e ->
            XposedLogger.d("JsAPI provider delivery failed: ${e.message}")
            DeliveryResult(false, e.message ?: e.javaClass.simpleName)
        }
    }

    private fun deliverViaLoopbackHttp(
        source: String,
        appPackage: String,
        rawPayload: String,
        capturedAtMs: Long,
        metaJson: String,
    ): DeliveryResult {
        return runCatching {
            val payload = JsonObject().apply {
                addProperty(HookBridgeContract.EXTRA_SOURCE, source)
                addProperty(HookBridgeContract.EXTRA_APP_PKG, appPackage)
                addProperty(HookBridgeContract.EXTRA_RAW_PAYLOAD, rawPayload)
                addProperty(HookBridgeContract.EXTRA_CAPTURED_AT_MS, capturedAtMs)
                addProperty(HookBridgeContract.EXTRA_META_JSON, metaJson)
            }.toString()

            val conn = (URL("${HookBridgeContract.LOCAL_BRIDGE_BASE_URL}/bridge/raw-event")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2000
                readTimeout = 3000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                val code = conn.responseCode
                if (code in 200..299) {
                    DeliveryResult(true, "loopback:HTTP_$code")
                } else {
                    DeliveryResult(false, "loopback:HTTP_$code")
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { e ->
            DeliveryResult(false, e.message ?: e.javaClass.simpleName)
        }
    }
}
