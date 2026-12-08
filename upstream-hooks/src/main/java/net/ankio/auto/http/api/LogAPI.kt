package net.ankio.auto.http.api

import android.util.Log
import de.robv.android.xposed.XposedBridge
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.LogModel

/**
 * Lightweight LogAPI shim routing upstream XposedLogger calls to XposedBridge / Logcat
 * without spinning up any embedded database or HTTP server.
 */
object LogAPI {
    private const val TAG = "LedgerCaptureHook"

    suspend fun add(level: LogLevel, app: String, location: String, message: String) {
        add(LogModel(level = level, app = app, location = location, message = message))
    }

    suspend fun add(logModel: LogModel) {
        val line = "[$TAG][${logModel.level}][${logModel.app}][${logModel.location}] ${logModel.message}"
        runCatching {
            if (logModel.level == LogLevel.ERROR || logModel.level == LogLevel.FATAL) {
                XposedBridge.log(line)
            }
        }
        Log.println(logModel.level.toAndroidLevel(), TAG, line)
    }
}
