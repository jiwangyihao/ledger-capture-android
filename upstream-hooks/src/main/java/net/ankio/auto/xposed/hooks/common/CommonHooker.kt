package net.ankio.auto.xposed.hooks.common

import net.ankio.auto.xposed.core.logger.XposedLogger

/**
 * No-op shim replacing upstream AutoAccounting's embedded Ktor server launcher.
 * LedgerCapture never runs a local JS/rule engine server inside target processes.
 */
object CommonHooker {
    fun init() {
        XposedLogger.d("CommonHooker: skipped in LedgerCapture lossless mode")
    }
}
