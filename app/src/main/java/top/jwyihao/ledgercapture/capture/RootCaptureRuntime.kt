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
import java.io.IOException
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
            if (uid / 100000 != 0) return@withLock RootCaptureState(false, false, "Root 自动采集仅支持主用户")
            val apk = context.applicationInfo.sourceDir
            val identity = RootCaptureProtocol.apkIdentity(apk)
            val current = runCatching { RootCaptureProtocol.request(uid, "status") }
            current.getOrNull()?.let { response ->
                preferences.edit().putBoolean(GRANTED, true).apply()
                if (response.identity == identity) return@withLock response.asState()
                val stopped = runCatching { RootCaptureProtocol.request(uid, "stop") }
                if (stopped.isFailure) return@withLock RootCaptureState(true, false,
                    "旧 Root 伴随进程无法停止: ${RootDiagnostics.describe(stopped.exceptionOrNull()!!)}")
                val stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (System.nanoTime() < stopDeadline) {
                    if (runCatching { RootCaptureProtocol.request(uid, "status") }.isFailure) break
                    Thread.sleep(80)
                }
            }
            // A denial is latched for this launcher revision + APK only. The old boolean latch
            // must not strand users upgrading from the broken, unsupervised launcher.
            if (!RootLaunch.shouldAttempt(preferences.getString(ATTEMPT_KEY, null), identity)) {
                return@withLock report(context, current.exceptionOrNull())
            }
            val launch = try { RootLaunch.create(diagnosticRoot(context), identity) } catch (error: Exception) {
                return@withLock RootCaptureState(false, false, "Root diagnostics: ${RootDiagnostics.describe(error)}")
            }
            val saved = preferences.edit().putString(ATTEMPT_KEY, launch.key)
                .putString(ATTEMPT_ID, launch.attempt).putString(ATTEMPT_APK, identity)
                .putBoolean(GRANTED, false).commit()
            if (!saved) return@withLock RootCaptureState(false, false, "本次启动记录保存失败，未请求 Root")
            val output = RootShell.run(launch.command(uid, apk, System.currentTimeMillis() / 1000 + 28),
                30, 4096, detachedLaunch = true)
            try {
                launch.record(output)
            } catch (error: IOException) {
                return@withLock RootCaptureState(launch.rootObserved(output), false,
                    "${launch.evidence(expanded = false)}\n${output.diagnostic()}\n诊断写入失败：${RootDiagnostics.describe(error)}")
            }
            val granted = launch.rootObserved(output)
            preferences.edit().putBoolean(GRANTED, granted).apply()
            if (!output.successful || !granted) {
                // The socket failure before su belongs to the previous probe, not this attempt.
                return@withLock report(context, null)
            }
            val startupDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(9)
            var response: RootCaptureProtocol.Response? = null
            var socketFailure: Throwable? = null
            while (System.nanoTime() < startupDeadline) {
                val status = runCatching { RootCaptureProtocol.request(uid, "status") }
                socketFailure = status.exceptionOrNull()
                response = status.getOrNull()?.takeIf { it.identity == identity }
                if (response?.running == true) break
                if (launch.hasExited()) return@withLock report(context, socketFailure)
                if (response != null && !response.detail.startsWith("LC_STARTING")) break
                Thread.sleep(100)
            }
            response?.asState() ?: report(context, socketFailure)
        }
    }

    /** One socket request, no su, no retry loop and no cached healthy detail on failure. */
    suspend fun inspect(context: Context): RootCaptureState = readStatus(context, expanded = false)

    private suspend fun readStatus(context: Context, expanded: Boolean): RootCaptureState = withContext(Dispatchers.IO) {
        val result = runCatching { RootCaptureProtocol.request(context.applicationInfo.uid, "status") }
        val live = result.getOrNull()
        if (live != null) {
            if (live.identity != RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir)) {
                return@withContext RootCaptureState(true, false, "APK 已更新，需重启 Root 伴随进程")
            }
            if (!expanded) return@withContext live.asState()
        }
        report(context, result.exceptionOrNull(), live, expanded)
    }

    /** Explicit user retry; never called by inspect/refresh. */
    suspend fun retry(context: Context): RootCaptureState = withContext(Dispatchers.IO) {
        mutex.withLock {
            val uid = context.applicationInfo.uid
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (runCatching { RootCaptureProtocol.request(uid, "status") }.isSuccess) {
                val attempt = RootLaunch.open(diagnosticRoot(context), preferences.getString(ATTEMPT_ID, "").orEmpty(),
                    preferences.getString(ATTEMPT_APK, "").orEmpty())
                val stopped = runCatching { RootCaptureProtocol.request(uid, "stop") }
                if (stopped.isFailure) return@withContext RootCaptureState(true, false,
                    "显式重试未能停止旧进程: ${RootDiagnostics.describe(stopped.exceptionOrNull()!!)}")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
                var stoppedCompletely = false
                while (System.nanoTime() < deadline) {
                    if (runCatching { RootCaptureProtocol.request(uid, "status") }.isFailure &&
                        (attempt == null || attempt.hasExited())) {
                        stoppedCompletely = true
                        break
                    }
                    Thread.sleep(80)
                }
                if (!stoppedCompletely) return@withContext RootCaptureState(true, false, "旧 Root 进程尚未退出；未启动重复实例")
            }
            preferences.edit().remove(ATTEMPT_KEY).commit()
        }
        ensureRunning(context)
    }

    suspend fun diagnostics(context: Context): String {
        val state = readStatus(context, expanded = true)
        return "root_observed=${state.rootGranted} running=${state.running}\n${state.detail}"
    }

    private fun diagnosticRoot(context: Context) = File(context.filesDir, "root-launch")

    private fun report(
        context: Context,
        socketError: Throwable?,
        live: RootCaptureProtocol.Response? = null,
        expanded: Boolean = false,
    ): RootCaptureState {
        // One preference snapshot prevents a retry from mixing an old attempt ID with a new APK.
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
        val identity = RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir)
        val current = saved[ATTEMPT_APK] == identity && saved[ATTEMPT_KEY] == RootLaunch.attemptKey(identity)
        val attempt = if (current) RootLaunch.open(diagnosticRoot(context), saved[ATTEMPT_ID] as? String ?: "", identity) else null
        val detail = buildString {
            if (live != null) appendLine(RootDiagnostics.shorten(RootDiagnostics.sanitize(live.detail), 300))
            if (attempt == null) append("无本次启动记录；未捕获 daemon stderr/stdout")
            else append(attempt.evidence(expanded))
            socketError?.let {
                append("\nsocket: ").append(RootDiagnostics.shorten(RootDiagnostics.describe(it), if (expanded) 500 else 110))
            }
            if (expanded && attempt != null) append("\napk_identity=$identity")
        }
        return RootCaptureState(live != null || (current && saved[GRANTED] == true), live?.running == true, detail)
    }

    suspend fun stop(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val result = runCatching { RootCaptureProtocol.request(context.applicationInfo.uid, "stop") }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(ATTEMPT_KEY).apply()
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
    private const val ATTEMPT_KEY = "launcher_attempt_key"
    private const val ATTEMPT_ID = "launcher_attempt_id"
    private const val ATTEMPT_APK = "launcher_attempt_apk"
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
            } catch (error: SecurityException) {
                throw error
            } catch (error: Exception) {
                throw IOException("Root socket $command failed", error)
            } finally {
                deadline.cancel(false)
            }
        }
    }
}
