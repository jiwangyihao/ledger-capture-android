package top.jwyihao.ledgercapture.capture

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** rootGranted is the last observed su result, not an inference from socket reachability. */
data class RootCaptureState(val rootGranted: Boolean, val running: Boolean, val detail: String)

object RootCaptureRuntime {
    private val mutex = Mutex()

    suspend fun ensureRunning(context: Context): RootCaptureState = withContext(Dispatchers.IO) {
        mutex.withLock {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val uid = context.applicationInfo.uid
            if (uid / 100000 != 0) {
                return@withLock RootCaptureState(false, false, "Root 自动采集仅支持主用户")
            }
            val apk = context.applicationInfo.sourceDir
            val identity = RootCaptureProtocol.apkIdentity(apk)
            val current = runCatching { RootCaptureProtocol.request(uid, "status") }.getOrNull()
            if (current != null) {
                preferences.edit().putBoolean(GRANTED, true).putBoolean(ATTEMPTED, false).apply()
                // The worker may be acquiring this provider while the host starts. A temporary
                // unhealthy/status-busy reply must never stop an otherwise current companion.
                // Its own watchdog handles a truly wedged worker.
                if (current.identity == identity) return@withLock current.asState()
                runCatching { RootCaptureProtocol.request(uid, "stop") }.getOrElse {
                    return@withLock RootCaptureState(true, false, "旧 Root 伴随进程无法停止")
                }
                // Acknowledgement precedes disconnect/unregister. Do not race a second connection.
                val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < stopDeadline) {
                    if (runCatching { RootCaptureProtocol.request(uid, "status") }.isFailure) break
                    Thread.sleep(80)
                }
            }
            if (preferences.getBoolean(ATTEMPTED, false)) {
                return@withLock RootCaptureState(
                    preferences.getBoolean(GRANTED, false), false,
                    preferences.getString(DETAIL, "Root 伴随进程未运行；关闭再开启可重试").orEmpty(),
                )
            }
            // Persist before launching: host recreation must not reopen a denied authorization UI.
            preferences.edit().putBoolean(ATTEMPTED, true).commit()
            val deadlineSeconds = System.currentTimeMillis() / 1000 + 28
            val command = buildString {
                append("[ \"$(id -u)\" = 0 ] || exit 77; printf 'ROOT_OK\\n'; ")
                // A delayed authorization cannot start a companion after our wall-clock deadline.
                append("[ \"$(date +%s)\" -le $deadlineSeconds ] || exit 78; ")
                append("CLASSPATH=${RootShell.quote(apk)} /system/bin/nohup /system/bin/setsid ")
                append("/system/bin/app_process /system/bin --nice-name=ledger-capture-root ")
                append("${RootCaptureDaemon::class.java.name} $uid ${RootShell.quote(apk)} ")
                append("</dev/null >/dev/null 2>&1 &")
            }
            val launch = runCatching { RootShell.run(command, 30, 4096) }
            val granted = launch.getOrNull()?.stdout?.toString(Charsets.US_ASCII)
                ?.lineSequence()?.any { it == "ROOT_OK" } == true
            if (!granted) {
                val detail = if (launch.isFailure) "Root 授权超时或 su 不可用；关闭再开启可重试"
                    else "Root 授权被拒绝或 su 不可用；关闭再开启可重试"
                preferences.edit().putBoolean(GRANTED, false).putString(DETAIL, detail).apply()
                return@withLock RootCaptureState(false, false, detail)
            }
            preferences.edit().putBoolean(GRANTED, true).apply()
            val startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9)
            var response: RootCaptureProtocol.Response? = null
            while (System.nanoTime() < startupDeadline) {
                response = runCatching { RootCaptureProtocol.request(uid, "status") }.getOrNull()
                if (response != null && response.identity == identity && response.detail != "正在连接 UiAutomation") break
                Thread.sleep(100)
            }
            val state = response?.takeIf { it.identity == identity }?.asState()
                ?: RootCaptureState(true, false, "Root 已授权，但伴随进程启动失败或无响应")
            preferences.edit().putString(DETAIL, state.detail).putBoolean(ATTEMPTED, !state.running).apply()
            state
        }
    }

    suspend fun inspect(context: Context): RootCaptureState = withContext(Dispatchers.IO) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val response = runCatching { RootCaptureProtocol.request(context.applicationInfo.uid, "status") }.getOrNull()
        if (response != null) {
            preferences.edit().putBoolean(GRANTED, true).putString(DETAIL, response.detail).apply()
            if (response.identity != RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir)) {
                RootCaptureState(true, false, "APK 已更新，需重启 Root 伴随进程")
            } else response.asState()
        } else {
            RootCaptureState(
                preferences.getBoolean(GRANTED, false), false,
                preferences.getString(DETAIL, "Root 伴随进程未运行").orEmpty()
                    .takeUnless { it == "自动采集监听中" } ?: "Root 伴随进程未运行或无响应",
            )
        }
    }

    suspend fun stop(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val result = runCatching { RootCaptureProtocol.request(context.applicationInfo.uid, "stop") }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(ATTEMPTED, false).putString(DETAIL, "自动采集已关闭").apply()
            // Disabled state is also read from the provider before every UI capture.
            if (result.isFailure && result.exceptionOrNull() is SecurityException) throw result.exceptionOrNull()!!
            Unit
        }
    }

    suspend fun captureScreenshotForPackageViaRoot(context: Context, packageName: String, contentHash: String): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(OrderPagePolicy.isSupportedPackage(packageName)) { "Unsupported screenshot package" }
                val response = RootCaptureProtocol.request(context.applicationInfo.uid, "screenshot", packageName, contentHash)
                check(response.identity == RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir)) { "Root companion APK changed" }
                check(response.running && response.bytes != null) { response.detail }
                response.bytes
            }
        }

    private const val PREFS = "root_capture_runtime"
    private const val GRANTED = "root_granted"
    private const val ATTEMPTED = "root_attempted"
    private const val DETAIL = "last_detail"
}

/** SO_PEERCRED authenticates both ends; neither endpoint trusts a claimed UID in the protocol. */
internal object RootCaptureProtocol {
    const val MAGIC = 0x4c435230
    const val VERSION = 2
    private val deadlines = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ledger-root-socket-deadline").apply { isDaemon = true }
    }

    data class Response(val identity: String, val running: Boolean, val detail: String, val bytes: ByteArray? = null) {
        fun asState() = RootCaptureState(true, running, detail)
    }

    fun socketName(uid: Int) = "ledger_capture_root_$uid"

    fun apkIdentity(path: String): String {
        val file = File(path)
        val input = "$path:${file.length()}:${file.lastModified()}".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
    }

    fun request(uid: Int, command: String, packageName: String = "", contentHash: String = ""): Response {
        LocalSocket().use { socket ->
            val timeout = if (command == "screenshot") 12000L else 3000L
            val deadline = deadlines.schedule({ runCatching { socket.close() } }, timeout, TimeUnit.MILLISECONDS)
            try {
                socket.connect(LocalSocketAddress(socketName(uid), LocalSocketAddress.Namespace.ABSTRACT))
                if (socket.peerCredentials.uid != 0) throw SecurityException("Root socket is not owned by root")
                socket.soTimeout = timeout.toInt()
                val output = DataOutputStream(socket.outputStream)
                output.writeInt(MAGIC)
                output.writeInt(VERSION)
                output.writeUTF(command)
                output.writeUTF(packageName)
                output.writeUTF(contentHash)
                output.flush()
                val input = DataInputStream(socket.inputStream)
                check(input.readInt() == MAGIC && input.readInt() == VERSION) { "Root protocol mismatch" }
                val identity = input.readUTF()
                val running = input.readBoolean()
                val detail = input.readUTF()
                val length = input.readInt()
                require(length in 0..RootOrderGrabber.MAX_SCREENSHOT_BYTES) { "Root screenshot exceeds 400 KiB" }
                val bytes = if (length > 0) ByteArray(length).also { input.readFully(it) } else null
                return Response(identity, running, detail, bytes)
            } finally {
                deadline.cancel(false)
            }
        }
    }
}
