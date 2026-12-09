package top.jwyihao.ledgercapture.capture

import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Explicit root utilities; autonomous captures use the package-checked companion instead. */
object RootOrderGrabber {
    const val MAX_SCREENSHOT_BYTES = 400 * 1024

    suspend fun dumpUiTreeViaRoot(): Result<UiTreeSerializer.SerializedUiTree> = withContext(Dispatchers.IO) {
        runCatching {
            val command = """
                dump=${'$'}(mktemp /data/local/tmp/ledger-order.XXXXXX) || exit 1
                trap 'rm -f "${'$'}dump"' EXIT
                uiautomator dump "${'$'}dump" >/dev/null && cat "${'$'}dump"
            """.trimIndent()
            val stdout = RootShell.checked(command, 10, 4 * 1024 * 1024)
            UiTreeSerializer.fromUiAutomatorXml(stdout.toString(Charsets.UTF_8))
        }
    }

    suspend fun captureScreenshotWebpViaRoot(
        maxBytes: Int = MAX_SCREENSHOT_BYTES,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            require(maxBytes > 0) { "Screenshot limit must be positive" }
            val pngBytes = RootShell.checked("screencap -p", 10, 32 * 1024 * 1024)
            val bitmap = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: error("Failed to decode root screenshot")
            try {
                RootScreenshotCompressor.compress(bitmap, maxBytes)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
