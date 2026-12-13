package top.jwyihao.ledgercapture.capture

import android.app.ActivityManager
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import top.jwyihao.ledgercapture.bridge.HookBridgeContract

/** The framework `content` command's external-provider route, for an unattached app_process. */
internal class RootCaptureProvider(private val hostUid: Int, private val apk: String) {
    private val managerType = Class.forName("android.app.IActivityManager")
    private val manager = ActivityManager::class.java.getDeclaredMethod("getService").invoke(null)
    private val acquire = managerType.getMethod(
        "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
        IBinder::class.java, String::class.java,
    )
    private val release = managerType.getMethod(
        "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
    )
    private val holderType = Class.forName("android.app.ContentProviderHolder")
    private val providerField = holderType.getField("provider")
    private val infoField = holderType.getField("info")
    private val providerType = Class.forName("android.content.IContentProvider")
    private val attribution: Any? = if (Build.VERSION.SDK_INT >= 31) {
        Class.forName("android.content.AttributionSource").getConstructor(
            Int::class.javaPrimitiveType, String::class.java, String::class.java,
        ).newInstance(Process.myUid(), "root", null)
    } else null
    private val call = when {
        Build.VERSION.SDK_INT >= 31 -> providerType.getMethod(
            "call", Class.forName("android.content.AttributionSource"), String::class.java,
            String::class.java, String::class.java, Bundle::class.java,
        )
        Build.VERSION.SDK_INT == 30 -> providerType.getMethod(
            "call", String::class.java, String::class.java, String::class.java,
            String::class.java, String::class.java, Bundle::class.java,
        )
        else -> providerType.getMethod(
            "call", String::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
        )
    }

    fun call(method: String, extras: Bundle?): Bundle {
        val token = Binder()
        val authority = HookBridgeContract.PROVIDER_AUTHORITY
        // AOSP content (Android 14/15/16) uses this exact four-argument external
        // acquisition and AttributionSource(uid, "root", null), not a host-app identity.
        val holder = checkNotNull(operation("provider-acquire") {
            acquire.invoke(manager, authority, 0, token, "ledger-capture-root")
        }) { "Root provider unavailable (user 0); check package visibility and Root Profile Binder/SELinux restrictions" }
        return withRootProviderReference(release = {
            operation("provider-release") { release.invoke(manager, authority, token, 0) }
        }) {
            // Trust the provider owner supplied by ActivityManager, not just fields in the reply.
            requireHostProvider(infoField.get(holder) as? ProviderInfo, hostUid, apk)
            val provider = checkNotNull(providerField.get(holder)) { "Root provider not published" }
            val result = operation("provider-call") { when {
                Build.VERSION.SDK_INT >= 31 -> call.invoke(provider, attribution, authority, method, null, extras)
                Build.VERSION.SDK_INT == 30 -> call.invoke(provider, null, null, authority, method, null, extras)
                else -> call.invoke(provider, null, authority, method, null, extras)
            } }
            checkNotNull(result as? Bundle) { "Root provider returned no result" }
        }
    }

    private inline fun <T> operation(stage: String, block: () -> T): T {
        try { return block() } catch (error: Throwable) {
            throw IllegalStateException("Root stage $stage failed", error)
        }
    }
}

internal fun requireHostProvider(info: ProviderInfo?, hostUid: Int, apk: String) {
    val owner = info?.applicationInfo
    check(info != null && owner != null && info.authority == HookBridgeContract.PROVIDER_AUTHORITY &&
        info.packageName == HookBridgeContract.HOST_PACKAGE && owner.packageName == HookBridgeContract.HOST_PACKAGE &&
        owner.uid == hostUid && owner.sourceDir == apk) { "provider-owner: host package, UID or APK mismatch" }
}
