package top.jwyihao.ledgercapture.ui

import android.app.Application
import android.content.Context
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34, 35], application = Application::class)
class MainWindowInsetsTest {
    @Test
    fun reservesStatusAndNavigationBarsWithoutAccumulatingOrDoubleDispatchingThem() {
        val root = FrameLayout(ApplicationProvider.getApplicationContext<Context>())
        root.setPadding(3, 5, 7, 11)
        MainWindowInsets.install(root)
        val input = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 48, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 32))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 300))
            .build()
        repeat(3) {
            val childInsets = ViewCompat.dispatchApplyWindowInsets(root, input)
            assertEquals(53, root.paddingTop)
            assertEquals(43, root.paddingBottom)
            assertEquals(3, root.paddingLeft)
            assertEquals(7, root.paddingRight)
            assertEquals(Insets.NONE, childInsets.getInsets(WindowInsetsCompat.Type.systemBars()))
            assertEquals(300, childInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
        }
    }

    @Test
    fun updatesForLandscapeCutoutAndBarVisibilityRatherThanRetainingPortraitPadding() {
        val root = FrameLayout(ApplicationProvider.getApplicationContext<Context>())
        MainWindowInsets.install(root)
        val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.dispatchApplyWindowInsets(root, WindowInsetsCompat.Builder()
            .setInsets(types, Insets.of(0, 48, 0, 32)).build())
        ViewCompat.dispatchApplyWindowInsets(root, WindowInsetsCompat.Builder()
            .setInsets(types, Insets.of(80, 0, 32, 0)).build())
        assertEquals(80, root.paddingLeft)
        assertEquals(32, root.paddingRight)
        assertEquals(0, root.paddingTop)
        assertEquals(0, root.paddingBottom)
        ViewCompat.dispatchApplyWindowInsets(root, WindowInsetsCompat.Builder()
            .setInsets(types, Insets.NONE).build())
        assertEquals(0, root.paddingLeft)
        assertEquals(0, root.paddingRight)
    }
}
