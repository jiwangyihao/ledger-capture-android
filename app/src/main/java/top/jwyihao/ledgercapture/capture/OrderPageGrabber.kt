package top.jwyihao.ledgercapture.capture

import com.google.gson.JsonObject
import top.jwyihao.ledgercapture.config.SecureConfigStore
import top.jwyihao.ledgercapture.crypto.WireContract
import top.jwyihao.ledgercapture.data.RawEventRepository

/**
 * Unified orchestrator for one-tap order detail page capture (Taobao, JD, Meituan, PDD,
 * Ele.me, Douyin, etc.). Prefers AccessibilityService when enabled and falls back to Root.
 */
class OrderPageGrabber(
    private val repository: RawEventRepository,
    private val configStore: SecureConfigStore,
) {
    data class GrabOutcome(
        val ok: Boolean,
        val method: String,
        val appPackage: String,
        val uiTreeHash: String?,
        val screenshotHash: String?,
        val screenshotBytes: Int,
        val error: String? = null,
    )

    suspend fun captureCurrentOrderPage(trigger: String): GrabOutcome {
        val nowMs = System.currentTimeMillis()
        val includeScreenshot = configStore.loadConfig().captureScreenshotOnTile

        val a11y = OrderAccessibilityService.instance
        val a11yTree = a11y?.captureActiveUiTree()

        val (method, tree) = if (a11yTree != null) {
            "accessibility" to a11yTree
        } else {
            val rootTree = RootOrderGrabber.dumpUiTreeViaRoot().getOrElse { err ->
                return GrabOutcome(
                    ok = false,
                    method = "none",
                    appPackage = "unknown",
                    uiTreeHash = null,
                    screenshotHash = null,
                    screenshotBytes = 0,
                    error = "无障碍未开启且 Root 抓取失败: ${err.message}",
                )
            }
            "root_uiautomator" to rootTree
        }

        val uiMeta = JsonObject().apply {
            addProperty("capture_method", method)
            addProperty("trigger", trigger)
            addProperty("node_count", tree.nodeCount)
        }.toString()

        val uiTreeHash = repository.enqueueRawEvent(
            source = WireContract.SOURCE_UI_TREE,
            appPkg = tree.appPackage,
            rawPayload = tree.json,
            capturedAtMs = nowMs,
            metaJson = uiMeta,
        )

        var screenshotHash: String? = null
        var screenshotSize = 0
        if (includeScreenshot) {
            val webpBytes = if (method == "accessibility" && a11y != null) {
                a11y.captureScreenshotWebp() ?: RootOrderGrabber.captureScreenshotWebpViaRoot().getOrNull()
            } else {
                RootOrderGrabber.captureScreenshotWebpViaRoot().getOrNull()
            }

            if (webpBytes != null && webpBytes.isNotEmpty()) {
                screenshotSize = webpBytes.size
                val shotMeta = JsonObject().apply {
                    addProperty("capture_method", method)
                    addProperty("trigger", trigger)
                    addProperty("paired_ui_tree_hash", uiTreeHash)
                    addProperty("bytes", webpBytes.size)
                }.toString()
                val shotPayload = JsonObject().apply {
                    addProperty("paired_ui_tree_hash", uiTreeHash)
                    addProperty("package_name", tree.appPackage)
                    addProperty("mime", "image/webp")
                    addProperty("bytes", webpBytes.size)
                }.toString()

                screenshotHash = repository.enqueueRawEvent(
                    source = WireContract.SOURCE_SCREENSHOT,
                    appPkg = tree.appPackage,
                    rawPayload = shotPayload,
                    capturedAtMs = nowMs + 1L,
                    metaJson = shotMeta,
                    attachmentBytes = webpBytes,
                    attachmentMime = "image/webp",
                )
            }
        }

        return GrabOutcome(
            ok = true,
            method = method,
            appPackage = tree.appPackage,
            uiTreeHash = uiTreeHash,
            screenshotHash = screenshotHash,
            screenshotBytes = screenshotSize,
        )
    }
}
