package top.jwyihao.ledgercapture.capture

import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Root shell fallback grabber using `su -c uiautomator dump /dev/tty` and `su -c screencap -p`
 * with WebP compression <= 400 KB.
 */
object RootOrderGrabber {

    suspend fun dumpUiTreeViaRoot(): Result<UiTreeSerializer.SerializedUiTree> = withContext(Dispatchers.IO) {
        runCatching {
            val stdout = runRootCommand("uiautomator dump /dev/tty", timeoutSec = 10)
            UiTreeSerializer.fromUiAutomatorXml(String(stdout, Charsets.UTF_8))
        }
    }

    suspend fun captureScreenshotWebpViaRoot(
        maxBytes: Int = OrderAccessibilityService.MAX_SCREENSHOT_BYTES,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val pngBytes = runRootCommand("screencap -p", timeoutSec = 10)
            val bitmap = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
                ?: error("Failed to decode screencap PNG (${pngBytes.size} bytes)")
            try {
                OrderAccessibilityService.compressBitmapToWebpLimit(bitmap, maxBytes)
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun runRootCommand(shellCmd: String, timeoutSec: Long): ByteArray {
        val process = ProcessBuilder("su", "-c", shellCmd)
            .redirectErrorStream(false)
            .start()
        val outBytes = process.inputStream.readBytes()
        val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Root command timed out: $shellCmd")
        }
        val exitCode = process.exitValue()
        if (exitCode != 0 && outBytes.isEmpty()) {
            val errText = process.errorStream.readBytes().toString(Charsets.UTF_8).trim()
            error("Root command failed (exit=$exitCode): $errText")
        }
        return outBytes
    }
}
