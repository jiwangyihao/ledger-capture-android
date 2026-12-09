package top.jwyihao.ledgercapture.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.Setting
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.capture.UiTreeSerializer

/**
 * Cross-process ContentProvider receiving 100% lossless raw payloads from
 * upstream AutoAccounting LSPosed hooks (`android`, `com.android.phone`, WeChat, Alipay).
 *
 * Calling this provider from hooked target processes automatically wakes the host app
 * without requiring a permanent foreground service.
 */
class RawEventBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context?.applicationContext ?: return Bundle().apply {
            putBoolean(HookBridgeContract.RESULT_OK, false)
            putString(HookBridgeContract.RESULT_ERROR, "provider_context_null")
        }
        val app = ctx as? LedgerCaptureApp

        return when (method) {
            HookBridgeContract.METHOD_PING -> Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, true)
            }

            HookBridgeContract.METHOD_GET_CAPTURE_STATE -> rootCall {
                Bundle().apply {
                    putBoolean(HookBridgeContract.RESULT_OK, true)
                    putBoolean(HookBridgeContract.EXTRA_ENABLED, app?.configStore?.isAutomaticCaptureEnabled() == true)
                }
            }

            HookBridgeContract.METHOD_ROOT_HEARTBEAT -> rootCall {
                app?.automaticCapture?.onRootHeartbeat(extras?.getString(HookBridgeContract.RESULT_ERROR))
                Bundle().apply { putBoolean(HookBridgeContract.RESULT_OK, app != null) }
            }

            HookBridgeContract.METHOD_ORDER_TREE -> rootCall {
                requireNotNull(app) { "missing_app" }
                requireNotNull(extras) { "missing_tree" }
                val raw = extras.getString(HookBridgeContract.EXTRA_RAW_PAYLOAD).orEmpty()
                require(raw.length <= 192 * 1024) { "tree_ipc_limit" }
                val result = runBlocking {
                    app.orderPageGrabber.acceptRootTree(
                        UiTreeSerializer.SerializedUiTree(
                            appPackage = extras.getString(HookBridgeContract.EXTRA_APP_PKG).orEmpty(),
                            json = raw,
                            nodeCount = extras.getInt(HookBridgeContract.EXTRA_NODE_COUNT),
                        ),
                        capturedAtMs = extras.getLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, System.currentTimeMillis()),
                    )
                }
                Bundle().apply {
                    putBoolean(HookBridgeContract.RESULT_OK, result.ok)
                    putString(HookBridgeContract.RESULT_EVENT_HASH, result.uiTreeHash)
                }
            }

            HookBridgeContract.METHOD_GET_SETTING -> {
                val key = extras?.getString(HookBridgeContract.EXTRA_SETTING_KEY).orEmpty()
                val def = extras?.getString(HookBridgeContract.EXTRA_SETTING_DEFAULT).orEmpty()
                val value = when (key) {
                    Setting.LISTENER_APP_LIST -> app?.configStore?.getNotificationAppWhitelist(def) ?: def
                    Setting.DATA_FILTER, Setting.DATA_FILTER_BLACKLIST -> ""
                    Setting.LOAD_SUCCESS -> "false"
                    else -> def
                }
                Bundle().apply {
                    putBoolean(HookBridgeContract.RESULT_OK, true)
                    putString(HookBridgeContract.EXTRA_SETTING_VALUE, value)
                }
            }

            HookBridgeContract.METHOD_INGEST_RAW_EVENT -> {
                if (extras == null || app == null) {
                    return Bundle().apply {
                        putBoolean(HookBridgeContract.RESULT_OK, false)
                        putString(HookBridgeContract.RESULT_ERROR, "missing_extras_or_app")
                    }
                }
                val source = extras.getString(HookBridgeContract.EXTRA_SOURCE).orEmpty()
                val appPkg = extras.getString(HookBridgeContract.EXTRA_APP_PKG).orEmpty()
                val rawPayload = extras.getString(HookBridgeContract.EXTRA_RAW_PAYLOAD).orEmpty()
                val capturedAtMs = extras.getLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, System.currentTimeMillis())
                val metaJson = extras.getString(HookBridgeContract.EXTRA_META_JSON) ?: "{}"

                runCatching {
                    val hash = runBlocking {
                        app.repository.enqueueRawEvent(
                            source = source,
                            appPkg = appPkg,
                            rawPayload = rawPayload,
                            capturedAtMs = capturedAtMs,
                            metaJson = metaJson,
                        )
                    }
                    app.automaticCapture.onHookEvent()
                    Bundle().apply {
                        putBoolean(HookBridgeContract.RESULT_OK, true)
                        putString(HookBridgeContract.RESULT_EVENT_HASH, hash)
                    }
                }.getOrElse { e ->
                    Bundle().apply {
                        putBoolean(HookBridgeContract.RESULT_OK, false)
                        putString(HookBridgeContract.RESULT_ERROR, e.message ?: e.javaClass.simpleName)
                    }
                }
            }

            else -> Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, false)
                putString(HookBridgeContract.RESULT_ERROR, "unknown_method:$method")
            }
        }
    }

    /** New privileged capture methods are never callable by arbitrary installed apps. */
    private inline fun rootCall(block: () -> Bundle): Bundle {
        if (Binder.getCallingUid() != 0) return Bundle().apply {
            putBoolean(HookBridgeContract.RESULT_OK, false)
            putString(HookBridgeContract.RESULT_ERROR, "root_caller_required")
        }
        return runCatching(block).getOrElse {
            (context?.applicationContext as? LedgerCaptureApp)?.automaticCapture?.recordCaptureError(it.javaClass.simpleName)
            Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, false)
                putString(HookBridgeContract.RESULT_ERROR, it.javaClass.simpleName)
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
