package top.jwyihao.ledgercapture.capture

import android.content.Context
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.jwyihao.ledgercapture.LedgerCaptureApp
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.data.RawEventRepository

/** Root-only order capture; existing raw hooks and wire events are unchanged. */
class OrderPageGrabber(
    private val repository: RawEventRepository,
    private val configStore: SecureConfigStore,
    private val context: Context,
) {
    private val captureLock = Mutex()
    private val attachmentScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    data class GrabOutcome(val ok: Boolean, val uiTreeHash: String? = null)

    suspend fun acceptRootTree(
        tree: UiTreeSerializer.SerializedUiTree,
        capturedAtMs: Long,
    ): GrabOutcome = captureLock.withLock {
        if (!configStore.isAutomaticCaptureEnabled()) return@withLock GrabOutcome(true)
        val content = OrderPagePolicy.analyze(tree) ?: return@withLock GrabOutcome(true)
        val meta = JsonObject().apply {
            addProperty("capture_method", "root_ui_automation")
            addProperty("trigger", "root_window_event")
            addProperty("node_count", tree.nodeCount)
            addProperty("content_sha256", content.hash)
            addProperty("page_kind", content.pageKind)
        }.toString()
        // Never rely on the earlier daemon decision across a Binder or queueing delay.
        if (!mayEnqueue()) return@withLock GrabOutcome(false)
        val eventHash = repository.enqueueOrderTreeIfNew(
            contentHash = content.hash,
            appPkg = tree.appPackage,
            rawPayload = content.payload,
            capturedAtMs = capturedAtMs,
            metaJson = meta,
        ) ?: return@withLock GrabOutcome(true)

        if (configStore.isAutomaticCaptureEnabled() && configStore.loadConfig().captureScreenshotOnTile) {
            // Return the durable tree receipt before the daemon services our screenshot callback.
            attachmentScope.launch { captureScreenshot(tree.appPackage, content.hash, eventHash, capturedAtMs) }
        }
        GrabOutcome(true, eventHash)
    }

    private fun mayEnqueue(): Boolean = try {
        HostScreenState.sample(context, configStore.isAutomaticCaptureEnabled()) == HostScreenState.AVAILABLE
    } catch (error: RuntimeException) {
        (context.applicationContext as LedgerCaptureApp).automaticCapture.recordCaptureError(
            "host-screen at enqueue: ${error.javaClass.simpleName}",
        )
        false
    }

    private suspend fun captureScreenshot(packageName: String, contentHash: String, eventHash: String, capturedAtMs: Long) {
        if (!configStore.isAutomaticCaptureEnabled()) return
        // Root checks screen/keyguard, package and the exact order content before AND after capture.
        val screenshot = RootCaptureRuntime.captureScreenshotForPackageViaRoot(context, packageName, contentHash).getOrNull() ?: return
        if (!mayEnqueue()) return
        repository.enqueueRawEvent(
            source = WireContract.SOURCE_SCREENSHOT,
            appPkg = packageName,
            rawPayload = JsonObject().apply {
                addProperty("paired_ui_tree_hash", eventHash)
                addProperty("package_name", packageName)
                addProperty("mime", "image/webp")
                addProperty("bytes", screenshot.size)
            }.toString(),
            capturedAtMs = capturedAtMs,
            metaJson = JsonObject().apply {
                addProperty("capture_method", "root_ui_automation")
                addProperty("paired_ui_tree_hash", eventHash)
            }.toString(),
            attachmentBytes = screenshot,
            attachmentMime = "image/webp",
        )
    }
}
