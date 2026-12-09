package top.jwyihao.ledgercapture.capture

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.graphics.Bitmap
import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.Context
import android.hardware.display.DisplayManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import top.jwyihao.ledgercapture.bridge.HookBridgeContract
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/** Root-owned, detached app_process entry point. It never injects into a shopping process. */
object RootCaptureDaemon {
    @JvmStatic
    fun main(args: Array<String>) {
        check(Process.myUid() == 0) { "Root is required" }
        require(args.size == 2) { "Expected host UID and APK path" }
        val uid = args[0].toInt()
        require(uid in 10000..99999) { "Only primary-user application UIDs are supported" }
        Looper.prepareMainLooper()
        // app_process normally has platform-domain access. Fail rather than fake support on a ROM
        // that restricts these required framework entry points, even for an authorized root process.
        val vmClass = Class.forName("dalvik.system.VMRuntime")
        val vm = vmClass.getDeclaredMethod("getRuntime").invoke(null)
        vmClass.getDeclaredMethod("setHiddenApiExemptions", Array<String>::class.java)
            .invoke(vm, arrayOf("L") as Any)
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getDeclaredMethod("systemMain").invoke(null)
        val context = threadClass.getDeclaredMethod("getSystemContext").invoke(thread) as Context
        val host = context.packageManager.getApplicationInfo(HookBridgeContract.HOST_PACKAGE, 0)
        require(host.uid == uid && host.sourceDir == args[1]) { "Host APK identity mismatch" }
        Companion(context, uid, args[1]).start()
        Looper.loop()
    }

    private class Companion(private val context: Context, private val hostUid: Int, private val apk: String) {
        private val identity = RootCaptureProtocol.apkIdentity(apk)
        private val socket = LocalServerSocket(RootCaptureProtocol.socketName(hostUid))
        private val workerThread = HandlerThread("ledger-root-ui").apply { start() }
        private val worker = Handler(workerThread.looper)
        private val timers = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "ledger-root-watchdog").apply { isDaemon = true }
        }
        private val deliveries = Executors.newSingleThreadExecutor { task ->
            Thread(task, "ledger-root-provider").apply { isDaemon = true }
        }
        private val clients = ThreadPoolExecutor(0, 3, 30, TimeUnit.SECONDS, SynchronousQueue(), { task ->
            Thread(task, "ledger-root-client").apply { isDaemon = true }
        })
        private val screenshotInFlight = AtomicBoolean(false)
        private val windowGeneration = AtomicLong()
        private val stopping = AtomicBoolean(false)
        private val provider = RootCaptureProvider()
        private val displays = context.getSystemService(DisplayManager::class.java)
        private val lastResponsive = AtomicLong(SystemClock.uptimeMillis())
        private val power = context.getSystemService(PowerManager::class.java)
        private val keyguard = context.getSystemService(KeyguardManager::class.java)
        private val activities = context.getSystemService(ActivityManager::class.java)
        private var automation: UiAutomation? = null
        @Volatile private var connected = false
        @Volatile private var healthy = false
        @Volatile private var detail = "正在连接 UiAutomation"
        private var pendingPackage: String? = null
        private var firstEventAt = 0L
        private var deliveryInFlight = false
        private var captureAfterDelivery = false
        private val capture = Runnable { captureTree() }
        private val heartbeat = object : Runnable {
            override fun run() {
                if (stopping.get()) return
                try {
                    val host = context.packageManager.getApplicationInfo(HookBridgeContract.HOST_PACKAGE, 0)
                    if (host.uid != hostUid || host.sourceDir != apk || RootCaptureProtocol.apkIdentity(apk) != identity) {
                        shutdown()
                        return
                    }
                    if (!isEnabled()) { shutdown(); return }
                    check(automation?.serviceInfo != null) { "UiAutomation disconnected" }
                    sendHeartbeat()
                } catch (error: Exception) {
                    fail("Root 状态检查失败：${error.javaClass.simpleName}")
                }
                worker.postDelayed(this, HEARTBEAT_MS)
            }
        }
        private val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                windowGeneration.incrementAndGet()
                cancelCapture()
                if (screenAvailable()) scheduleForeground()
            }
        }

        fun start() {
            Thread({ serve() }, "ledger-root-control").apply { isDaemon = true; start() }
            displays.registerDisplayListener(displayListener, worker)
            // Monitor only event-loop liveness, not screen contents. A dead Binder/UI worker
            // must not leave a supposedly-running companion behind indefinitely.
            timers.scheduleAtFixedRate({
                val now = SystemClock.uptimeMillis()
                if (now - lastResponsive.get() > 20000) Process.killProcess(Process.myPid())
                worker.post { lastResponsive.set(SystemClock.uptimeMillis()) }
            }, 5, 5, TimeUnit.SECONDS)
            worker.post {
                try {
                    val connectionClass = Class.forName("android.app.IUiAutomationConnection")
                    val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
                    val instance = UiAutomation::class.java.getConstructor(Looper::class.java, connectionClass)
                        .newInstance(Looper.getMainLooper(), connection)
                    automation = instance
                    guarded {
                        UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                            .invoke(instance, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                    }
                    instance.serviceInfo = requireNotNull(instance.serviceInfo).apply {
                        eventTypes = EVENT_TYPES
                        notificationTimeout = 0
                        flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    }
                    instance.setOnAccessibilityEventListener { event ->
                        val type = event.eventType
                        val packageName = event.packageName?.toString().orEmpty()
                        if (type and WINDOW_EVENTS != 0) windowGeneration.incrementAndGet()
                        @Suppress("DEPRECATION")
                        event.recycle()
                        worker.post { onUiEvent(type, packageName) }
                    }
                    connected = true
                    healthy = true
                    detail = "自动采集监听中"
                    worker.post(heartbeat)
                    scheduleForeground()
                } catch (error: Exception) {
                    fail("UiAutomation 启动失败：${error.javaClass.simpleName}")
                }
            }
        }

        private fun onUiEvent(type: Int, packageName: String) {
            if (!connected || stopping.get()) return
            if (!screenAvailable()) { cancelCapture(); return }
            if (type and WINDOW_EVENTS != 0) {
                // Window metadata, not UI text, determines whether an unsupported event was merely
                // an IME/overlay or an actual foreground transition. No system UI tree is serialized.
                val foreground = foregroundPackage()
                if (foreground == null || !OrderPagePolicy.isSupportedPackage(foreground)) {
                    cancelCapture()
                    return
                }
                schedule(foreground)
            } else if (OrderPagePolicy.isSupportedPackage(packageName)) {
                schedule(packageName)
            }
        }

        private fun scheduleForeground() {
            if (!connected || !screenAvailable() || stopping.get()) return
            foregroundPackage()?.takeIf { OrderPagePolicy.isSupportedPackage(it) }?.let { schedule(it) }
        }

        private fun schedule(packageName: String) {
            val now = SystemClock.uptimeMillis()
            if (pendingPackage != packageName) {
                firstEventAt = now
                pendingPackage = packageName
            }
            worker.removeCallbacks(capture)
            worker.postAtTime(capture, minOf(now + DEBOUNCE_MS, firstEventAt + MAX_DEBOUNCE_MS))
        }

        private fun cancelCapture() {
            worker.removeCallbacks(capture)
            pendingPackage = null
            firstEventAt = 0
            captureAfterDelivery = false
        }

        private fun screenAvailable() = power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked

        @Suppress("DEPRECATION")
        private fun foregroundPackage(): String? {
            val task = activities.getRunningTasks(1).firstOrNull() ?: return null
            return task.topActivity?.packageName
        }

        private fun isEnabled(): Boolean {
            val response = providerCall(HookBridgeContract.METHOD_GET_CAPTURE_STATE, null)
            return response.getBoolean(HookBridgeContract.EXTRA_ENABLED, false)
        }

        private fun checkedRoot(packageName: String): AccessibilityNodeInfo {
            check(!stopping.get()) { "Root capture is stopping" }
            check(screenAvailable()) { "Screen is off or locked" }
            check(OrderPagePolicy.isSupportedPackage(packageName) && foregroundPackage() == packageName) { "Foreground package changed" }
            val ui = checkNotNull(automation)
            val windows = ui.windows
            try {
                val focused = windows.firstOrNull { it.isFocused }
                check(focused != null && focused.type == AccessibilityWindowInfo.TYPE_APPLICATION) { "Non-application window is focused" }
                val active = windows.firstOrNull { it.isActive }
                check(active != null && active.id == focused.id && active.type == AccessibilityWindowInfo.TYPE_APPLICATION) { "Active window is not the foreground application" }
                val root = checkNotNull(ui.rootInActiveWindow) { "Foreground UI root unavailable" }
                if (root.packageName?.toString() != packageName || root.windowId != focused.id) {
                    recycle(root)
                    error("UI root package or window changed")
                }
                return root
            } finally {
                @Suppress("DEPRECATION")
                windows.forEach { it.recycle() }
            }
        }

        private fun captureTree() {
            val packageName = pendingPackage ?: return
            pendingPackage = null
            firstEventAt = 0
            if (!screenAvailable() || foregroundPackage() != packageName) return
            if (deliveryInFlight) { captureAfterDelivery = true; return }
            try {
                val tree = guarded {
                    if (!isEnabled()) { shutdown(); return@guarded null }
                    val root = checkedRoot(packageName)
                    try { UiTreeSerializer.fromAccessibilityNode(root) } finally { recycle(root) }
                } ?: return
                val after = checkedRoot(packageName)
                recycle(after)
                check(tree.appPackage == packageName) { "Serialized package changed" }
                val extras = Bundle().apply {
                    putString(HookBridgeContract.EXTRA_APP_PKG, packageName)
                    putString(HookBridgeContract.EXTRA_RAW_PAYLOAD, tree.json)
                    putInt(HookBridgeContract.EXTRA_NODE_COUNT, tree.nodeCount)
                    putLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, System.currentTimeMillis())
                }
                val parcel = Parcel.obtain()
                try {
                    extras.writeToParcel(parcel, 0)
                    if (parcel.dataSize() > MAX_TREE_PARCEL_BYTES) {
                        throw CaptureFailure("完整 UI 树超过 384 KiB 安全 Binder 限制，未投递")
                    }
                } finally { parcel.recycle() }
                deliveryInFlight = true
                deliveries.execute {
                    val result = runCatching { providerCall(HookBridgeContract.METHOD_ORDER_TREE, extras) }
                    worker.post {
                        deliveryInFlight = false
                        if (result.isFailure) fail("订单树投递失败：${result.exceptionOrNull()!!.javaClass.simpleName}")
                        else { healthy = true; detail = "自动采集监听中" }
                        if (captureAfterDelivery && !stopping.get()) {
                            captureAfterDelivery = false
                            scheduleForeground()
                        }
                    }
                }
            } catch (error: Exception) {
                val reason = if (error is IllegalStateException || error is IllegalArgumentException) {
                    error.message?.take(180) ?: error.javaClass.simpleName
                } else error.javaClass.simpleName
                fail("订单树采集失败：$reason")
            }
        }


        private fun screenshot(packageName: String, contentHash: String): ByteArray {
            require(OrderPagePolicy.isSupportedPackage(packageName)) { "Unsupported screenshot package" }
            require(contentHash.length == 64 && contentHash.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid expected order content hash" }
            check(isEnabled()) { "Automatic capture is disabled" }
            val generation = windowGeneration.get()
            val before = checkedRoot(packageName)
            val window = before.windowId
            val bounds = try {
                checkOrderHash(before, contentHash)
                RootCaptureWindows.screenshotBounds(checkNotNull(automation), before)
            } finally { recycle(before) }
            val bitmap = checkNotNull(automation?.takeScreenshot()) { "Root screenshot unavailable" }
            try {
                check(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= bitmap.width && bounds.bottom <= bitmap.height) {
                    "Screenshot bounds do not match the default display"
                }
                val after = checkedRoot(packageName)
                try {
                    checkOrderHash(after, contentHash)
                    check(after.windowId == window && RootCaptureWindows.screenshotBounds(checkNotNull(automation), after) == bounds &&
                        windowGeneration.get() == generation) { "Foreground window changed during screenshot" }
                } finally { recycle(after) }
                val cropped = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
                val bytes = try { RootScreenshotCompressor.compress(cropped) }
                    finally { if (cropped !== bitmap) cropped.recycle() }
                // Encoding may take time too. Never attach data after a foreground/lock transition.
                val finalRoot = checkedRoot(packageName)
                try {
                    checkOrderHash(finalRoot, contentHash)
                    check(finalRoot.windowId == window && RootCaptureWindows.screenshotBounds(checkNotNull(automation), finalRoot) == bounds &&
                        windowGeneration.get() == generation) { "Foreground window changed while encoding" }
                } finally { recycle(finalRoot) }
                check(isEnabled()) { "Automatic capture was disabled during screenshot" }
                check(bytes.size <= RootOrderGrabber.MAX_SCREENSHOT_BYTES) { "Screenshot exceeds 400 KiB" }
                return bytes
            } finally { bitmap.recycle() }
        }

        private fun checkOrderHash(root: AccessibilityNodeInfo, expectedHash: String) {
            val tree = UiTreeSerializer.fromAccessibilityNode(root)
            check(OrderPagePolicy.analyze(tree)?.hash == expectedHash) { "Foreground order content changed" }
        }
        private class CaptureFailure(message: String) : IllegalStateException(message)


        private fun serve() {
            while (!stopping.get()) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                if (client.peerCredentials.uid != hostUid && client.peerCredentials.uid != 0) {
                    client.close()
                    continue
                }
                try {
                    clients.execute {
                        client.use {
                            try { handleClient(it) } catch (_: Exception) { /* Never log UI payloads. */ }
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) { client.close() }
            }
        }

        private fun handleClient(client: LocalSocket) {
            val uid = client.peerCredentials.uid
            if (uid != hostUid && uid != 0) return
            client.soTimeout = 2500
            val input = DataInputStream(client.inputStream)
            if (input.readInt() != RootCaptureProtocol.MAGIC || input.readInt() != RootCaptureProtocol.VERSION) return
            val command = input.readUTF()
            val packageName = input.readUTF()
            val contentHash = input.readUTF()
            var bytes: ByteArray? = null
            var replyDetail = detail
            var running = false
            when (command) {
                "status" -> {
                    val responsive = CountDownLatch(1)
                    worker.post { responsive.countDown() }
                    running = responsive.await(1500, TimeUnit.MILLISECONDS) && connected && healthy && !stopping.get()
                    replyDetail = if (connected && responsive.count > 0) "Root UI 工作线程无响应" else detail
                }
                "stop" -> { replyDetail = "自动采集已关闭" }
                "screenshot" -> {
                    if (!screenshotInFlight.compareAndSet(false, true)) {
                        replyDetail = "Root 截屏忙，请等待当前截屏完成"
                    } else {
                        try {
                            val done = CountDownLatch(1)
                            val active = AtomicBoolean(true)
                            var result: Result<ByteArray>? = null
                            worker.post {
                                if (active.get()) result = runCatching { guarded { screenshot(packageName, contentHash) } }
                                done.countDown()
                            }
                            if (done.await(9, TimeUnit.SECONDS)) {
                                bytes = result?.getOrNull()
                                running = bytes != null && !stopping.get()
                                replyDetail = if (running) "截屏完成" else "截屏失败：${result?.exceptionOrNull()?.javaClass?.simpleName}"
                            } else replyDetail = "Root 截屏超时"
                            active.set(false)
                        } finally { screenshotInFlight.set(false) }
                    }
                }
                else -> return
            }
            val output = DataOutputStream(client.outputStream)
            output.writeInt(RootCaptureProtocol.MAGIC)
            output.writeInt(RootCaptureProtocol.VERSION)
            output.writeUTF(identity)
            output.writeBoolean(running)
            output.writeUTF(replyDetail.take(240))
            output.writeInt(bytes?.size ?: 0)
            bytes?.let { output.write(it) }
            output.flush()
            if (command == "stop") {
                stopping.set(true)
                timers.schedule({ Process.killProcess(Process.myPid()) }, 3, TimeUnit.SECONDS)
                worker.post { shutdown() }
            }
        }

        private fun fail(message: String) {
            healthy = false
            detail = message
            runCatching { sendHeartbeat() }
        }

        private fun sendHeartbeat() {
            providerCall(HookBridgeContract.METHOD_ROOT_HEARTBEAT, Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, connected && healthy && !stopping.get())
                putString(HookBridgeContract.EXTRA_RAW_PAYLOAD, detail.take(240))
                if (!healthy) putString(HookBridgeContract.RESULT_ERROR, detail.take(240))
                putLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, System.currentTimeMillis())
            })
        }

        private fun providerCall(method: String, extras: Bundle?): Bundle = guarded {
            val result = provider.call(method, extras)
            check(result.getBoolean(HookBridgeContract.RESULT_OK, false)) {
                "Root provider rejected $method: ${result.getString(HookBridgeContract.RESULT_ERROR).orEmpty().take(80)}"
            }
            result
        }

        private fun <T> guarded(block: () -> T): T {
            // A wedged Binder cannot leave a socket pretending to be a live capture runtime.
            val deadline = timers.schedule({ Process.killProcess(Process.myPid()) }, 15, TimeUnit.SECONDS)
            try { return block() } finally { deadline.cancel(false) }
        }

        private fun shutdown() {
            stopping.set(true)
            connected = false
            healthy = false
            detail = "自动采集已关闭"
            worker.removeCallbacksAndMessages(null)
            runCatching { socket.close() }
            runCatching { displays.unregisterDisplayListener(displayListener) }
            timers.schedule({ Process.killProcess(Process.myPid()) }, 3, TimeUnit.SECONDS)
            runCatching {
                automation?.setOnAccessibilityEventListener(null)
                automation?.let { UiAutomation::class.java.getMethod("disconnect").invoke(it) }
            }
            exitProcess(0)
        }

        @Suppress("DEPRECATION")
        private fun recycle(node: AccessibilityNodeInfo) = node.recycle()
    }

    private const val DEBOUNCE_MS = 700L
    private const val MAX_DEBOUNCE_MS = 2500L
    private const val HEARTBEAT_MS = 15000L
    private const val MAX_TREE_PARCEL_BYTES = 384 * 1024
    private const val WINDOW_EVENTS = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
    private const val EVENT_TYPES = WINDOW_EVENTS or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
        AccessibilityEvent.TYPE_VIEW_SCROLLED or AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
}
