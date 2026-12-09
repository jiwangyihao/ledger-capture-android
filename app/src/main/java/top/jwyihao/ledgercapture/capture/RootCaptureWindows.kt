package top.jwyihao.ledgercapture.capture

import android.app.UiAutomation
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Never return another split-screen app, notification, IME or overlay in an order attachment. */
internal object RootCaptureWindows {
    fun screenshotBounds(ui: UiAutomation, root: AccessibilityNodeInfo): Rect {
        val bounds = Rect().also { root.getBoundsInScreen(it) }
        val windows = ui.windows
        try {
            val application = checkNotNull(windows.firstOrNull { it.id == root.windowId && it.isFocused }) {
                "Screenshot application window changed"
            }
            val windowBounds = Rect().also { application.getBoundsInScreen(it) }
            check(bounds.intersect(windowBounds) && !bounds.isEmpty) { "Empty screenshot application bounds" }
            // Accessibility windows are ordered by layer, but do not rely on list ordering here.
            for (overlay in windows) {
                if (overlay.layer <= application.layer) continue
                val obstruction = Rect().also { overlay.getBoundsInScreen(it) }
                if (!Rect.intersects(bounds, obstruction)) continue
                // These are framework window titles, not package-name guesses. Unknown OEM bars
                // fail closed, just like a notification banner or an application overlay.
                val title = overlay.title?.toString()
                check(overlay.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                    (title == "StatusBar" || title == "NavigationBar")) { "An overlay obscures the order window" }
                when {
                    obstruction.left <= bounds.left && obstruction.right >= bounds.right &&
                        obstruction.top <= bounds.top && obstruction.bottom < bounds.bottom -> bounds.top = obstruction.bottom
                    obstruction.left <= bounds.left && obstruction.right >= bounds.right &&
                        obstruction.bottom >= bounds.bottom && obstruction.top > bounds.top -> bounds.bottom = obstruction.top
                    obstruction.top <= bounds.top && obstruction.bottom >= bounds.bottom &&
                        obstruction.left <= bounds.left && obstruction.right < bounds.right -> bounds.left = obstruction.right
                    obstruction.top <= bounds.top && obstruction.bottom >= bounds.bottom &&
                        obstruction.right >= bounds.right && obstruction.left > bounds.left -> bounds.right = obstruction.left
                    else -> error("System window cannot be excluded safely")
                }
            }
            check(!bounds.isEmpty) { "No unobscured order screenshot area" }
            return bounds
        } finally {
            @Suppress("DEPRECATION")
            windows.forEach { it.recycle() }
        }
    }
}
