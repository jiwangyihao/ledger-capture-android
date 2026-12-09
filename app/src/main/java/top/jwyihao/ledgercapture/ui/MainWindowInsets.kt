package top.jwyihao.ledgercapture.ui

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach

/** One owner for system-bar/cutout space; Material children must not add it a second time. */
internal object MainWindowInsets {
    fun install(root: View) {
        val left = root.paddingLeft
        val top = root.paddingTop
        val right = root.paddingRight
        val bottom = root.paddingBottom
        val safeTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(safeTypes)
            view.setPadding(left + safe.left, top + safe.top, right + safe.right, bottom + safe.bottom)
            // Do not consume IME insets. Only mask the bars already handled by this root,
            // including their stable values used by Material's bottom navigation listener.
            WindowInsetsCompat.Builder(insets)
                .setInsets(safeTypes, Insets.NONE)
                .setInsetsIgnoringVisibility(safeTypes, Insets.NONE)
                .build()
        }
        root.doOnAttach { ViewCompat.requestApplyInsets(it) }
    }
}
