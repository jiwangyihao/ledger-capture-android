package top.jwyihao.ledgercapture.capture

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.os.Process
import top.jwyihao.ledgercapture.bridge.HookBridgeContract
import java.io.File
import java.io.FileInputStream

internal inline fun <T> rootDaemonStage(name: String, block: () -> T): T {
    RootDiagnostics.stage(name)
    try {
        return block()
    } catch (error: Throwable) {
        throw IllegalStateException("Root stage $name failed", error)
    }
}

internal object RootDaemonBootstrap {
    private val identityFields = setOf("Uid", "Gid", "CapInh", "CapPrm", "CapEff", "CapBnd", "NoNewPrivs", "Seccomp")

    fun context(): Context {
        rootDaemonStage("hidden-api") {
            val type = Class.forName("dalvik.system.VMRuntime")
            val vm = type.getDeclaredMethod("getRuntime").invoke(null)
            type.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
                .invoke(vm, arrayOf("L") as Any)
        }
        rootDaemonStage("main-looper") {
            // app_process -> RuntimeInit does not prepare a Looper. systemMain constructs
            // ActivityThread's main Handler; unlike ActivityThread.main it does not prepare it.
            // These contracts are unchanged in android-{14,15,16}.0.0_r1.
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            check(Looper.myLooper() === Looper.getMainLooper()) { "Bootstrap is not on the main Looper" }
        }
        return rootDaemonStage("activity-thread-system-main") {
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getDeclaredMethod("systemMain").invoke(null)
            // systemMain attaches a system Application, not a package-bound app. In AOSP
            // currentProcessName() is legitimately null here (mBoundApplication is null).
            // Do not fabricate AppBindData or impersonate the host/system_server.
            type.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        }
    }

    fun validateHost(context: Context, hostUid: Int, apk: String): ApplicationInfo {
        val host = context.packageManager.getApplicationInfo(HookBridgeContract.HOST_PACKAGE, 0)
        require(host.packageName == HookBridgeContract.HOST_PACKAGE && host.uid == hostUid && host.sourceDir == apk) {
            "Host package/UID/base APK identity mismatch"
        }
        readableApk(host.sourceDir)
        host.splitSourceDirs?.forEach(::readableApk)
        return host
    }

    private fun readableApk(path: String) {
        // Actually open it first: File.isFile/canRead can hide EACCES/ENOENT.
        FileInputStream(path).use {
            require(File(path).isFile) { "Installed APK is not a regular file: $path" }
            require(it.read() >= 0) { "Installed APK is empty: $path" }
        }
    }

    fun logRootIdentity() {
        System.err.println("LC_ROOT identity uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT}; Root Profile uid/domain/caps are reported, never overridden")
        for ((path, filter) in listOf(
            "/proc/self/attr/current" to { _: String -> true },
            "/proc/self/status" to { line: String -> line.substringBefore(':') in identityFields },
        )) {
            try {
                File(path).useLines { lines -> lines.filter(filter).forEach { System.err.println("LC_ROOT identity ${RootDiagnostics.sanitize(it)}") } }
            } catch (error: Throwable) {
                System.err.println("LC_ROOT identity-unavailable ${RootDiagnostics.describe(error)}")
            }
        }
    }
}
