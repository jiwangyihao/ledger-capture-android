package top.jwyihao.ledgercapture.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/**
 * Optional AccessibilityService for non-root lossless capture of the active order detail page
 * (UI tree JSON + optional Android 11+ screenshot compressed to WebP <= 400 KB).
 */
class OrderAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand capture only (triggered via Quick Settings tile or button); zero background overhead.
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun captureActiveUiTree(): UiTreeSerializer.SerializedUiTree? {
        val root = rootInActiveWindow ?: return null
        return runCatching { UiTreeSerializer.fromAccessibilityNode(root) }.getOrNull()
    }

    suspend fun captureScreenshotWebp(maxBytes: Int = MAX_SCREENSHOT_BYTES): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val bitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(
                            screenshot.hardwareBuffer,
                            screenshot.colorSpace,
                        )
                        val copy = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        screenshot.hardwareBuffer.close()
                        if (cont.isActive) cont.resume(copy)
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        } ?: return null

        return try {
            compressBitmapToWebpLimit(bitmap, maxBytes)
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        const val MAX_SCREENSHOT_BYTES = 400 * 1024

        @Volatile
        var instance: OrderAccessibilityService? = null
            private set

        @Suppress("DEPRECATION")
        fun compressBitmapToWebpLimit(source: Bitmap, maxBytes: Int = MAX_SCREENSHOT_BYTES): ByteArray {
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }

            var current = source
            var scaled = false
            try {
                for (scaleStep in 0..3) {
                    for (quality in intArrayOf(78, 64, 50, 38, 28)) {
                        val baos = ByteArrayOutputStream()
                        current.compress(format, quality, baos)
                        val bytes = baos.toByteArray()
                        if (bytes.size <= maxBytes) {
                            return bytes
                        }
                    }
                    val nextW = (current.width * 0.75f).toInt().coerceAtLeast(360)
                    val nextH = (current.height * 0.75f).toInt().coerceAtLeast(640)
                    val resized = Bitmap.createScaledBitmap(current, nextW, nextH, true)
                    if (scaled) current.recycle()
                    current = resized
                    scaled = true
                }
                val finalOut = ByteArrayOutputStream()
                current.compress(format, 24, finalOut)
                return finalOut.toByteArray()
            } finally {
                if (scaled && current !== source) {
                    current.recycle()
                }
            }
        }
    }
}
