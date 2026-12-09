package top.jwyihao.ledgercapture.capture

import android.app.ActivityManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import top.jwyihao.ledgercapture.bridge.HookBridgeContract

/** The framework `content` command's external-provider route, for an unattached app_process. */
internal class RootCaptureProvider {
    private val managerType = Class.forName("android.app.IActivityManager")
    private val manager = ActivityManager::class.java.getDeclaredMethod("getService").invoke(null)
    private val acquire = managerType.getMethod(
        "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
        IBinder::class.java, String::class.java,
    )
    private val release = managerType.getMethod(
        "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
    )
    private val providerField = Class.forName("android.app.ContentProviderHolder").getField("provider")
    private val providerType = Class.forName("android.content.IContentProvider")
    private val attribution: Any? = if (Build.VERSION.SDK_INT >= 31) {
        Class.forName("android.content.AttributionSource").getConstructor(
            Int::class.javaPrimitiveType, String::class.java, String::class.java,
        ).newInstance(0, "root", null)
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
        val holder = checkNotNull(acquire.invoke(manager, authority, 0, token, "ledger-capture-root")) {
            "Root provider unavailable"
        }
        try {
            val provider = checkNotNull(providerField.get(holder)) { "Root provider not published" }
            val result = when {
                Build.VERSION.SDK_INT >= 31 -> call.invoke(provider, attribution, authority, method, null, extras)
                Build.VERSION.SDK_INT == 30 -> call.invoke(provider, null, null, authority, method, null, extras)
                else -> call.invoke(provider, null, authority, method, null, extras)
            }
            return checkNotNull(result as? Bundle) { "Root provider returned no result" }
        } finally {
            release.invoke(manager, authority, token, 0)
        }
    }
}
