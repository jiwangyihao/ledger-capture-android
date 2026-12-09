package top.jwyihao.ledgercapture.capture

import android.graphics.Bitmap
import android.os.Build
import java.io.ByteArrayOutputStream

internal object RootScreenshotCompressor {
    const val MAX_BYTES = 400 * 1024

    @Suppress("DEPRECATION")
    fun compress(source: Bitmap, requestedMaxBytes: Int = MAX_BYTES): ByteArray {
        require(requestedMaxBytes > 0) { "Screenshot limit must be positive" }
        val limit = minOf(requestedMaxBytes, MAX_BYTES)
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        var current = source
        try {
            while (true) {
                for (quality in intArrayOf(78, 64, 50, 38, 28, 20)) {
                    val output = ByteArrayOutputStream()
                    check(current.compress(format, quality, output)) { "WebP encoder failed" }
                    if (output.size() <= limit) return output.toByteArray()
                }
                check(current.width > 1 || current.height > 1) { "Screenshot cannot fit the byte limit" }
                val width = (current.width * 3 / 4).coerceAtLeast(1)
                val height = (current.height * 3 / 4).coerceAtLeast(1)
                val resized = Bitmap.createScaledBitmap(current, width, height, true)
                if (current !== source) current.recycle()
                current = resized
            }
        } finally {
            if (current !== source) current.recycle()
        }
    }
}
