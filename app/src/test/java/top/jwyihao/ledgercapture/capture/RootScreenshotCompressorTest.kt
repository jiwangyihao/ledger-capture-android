package top.jwyihao.ledgercapture.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootScreenshotCompressorTest {
    @Test fun noisyScreenFitsRequestedBoundAndRemainsDecodable() {
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val random = Random(30)
        val pixels = IntArray(512 * 512) { random.nextInt() or (0xff shl 24) }
        bitmap.setPixels(pixels, 0, 512, 0, 0, 512, 512)
        try {
            val bytes = RootScreenshotCompressor.compress(bitmap, 32 * 1024)
            assertTrue("Oversized attachment", bytes.size <= 32 * 1024)
            val decoded = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) {
                "Attachment is not a usable WebP image"
            }
            try {
                assertEquals("RIFF", bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII))
                assertTrue(decoded.width in 1..512 && decoded.height in 1..512)
            } finally { decoded.recycle() }
        } finally { bitmap.recycle() }
    }
}
