package net.ankio.auto.xposed.hooks.self

import net.ankio.auto.BuildConfig
import net.ankio.auto.xposed.core.api.HookerManifest
import net.ankio.auto.xposed.core.api.PartHooker
import net.ankio.auto.xposed.core.hook.Hooker
import net.ankio.dex.model.Clazz

/**
 * Self-hook inside LedgerCapture's own process so the status screen can verify
 * whether LSPosed has activated this module.
 */
class SelfActiveHooker : HookerManifest() {
    override val packageName: String = BuildConfig.APPLICATION_ID
    override val appName: String = "LedgerCapture"
    override var applicationName: String = ""

    override fun hookLoadPackage() = Unit

    override var partHookers: MutableList<PartHooker> = mutableListOf(
        object : PartHooker() {
            override fun hook() {
                val moduleClass = Hooker.loader("net.ankio.auto.xposed.XposedModule")
                Hooker.replaceReturn(moduleClass, "active", true)
            }
        }
    )

    override var rules: MutableList<Clazz> = mutableListOf()
}
