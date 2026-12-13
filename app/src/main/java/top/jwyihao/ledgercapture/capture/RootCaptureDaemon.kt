package top.jwyihao.ledgercapture.capture

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.graphics.Bitmap
import android.app.UiAutomation
import android.content.Context
import android.hardware.display.DisplayManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Parcel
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
        try {
            RootDiagnostics.installStderr()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                System.err.println("LC_ROOT uncaught stage=callback thread=${thread.name}: ${RootDiagnostics.describe(error)}")
                exitProcess(1)
            }
            RootDaemonBootstrap.logRootIdentity()
            rootDaemonStage("arguments") {
                check(Process.myUid() == 0) { "Root Profile UID is ${Process.myUid()}, expected 0; profile is not modified" }
                require(args.size == 2) { "Expected host UID and APK path" }
                require(args[0].toInt() in 10000..99999) { "Only primary-user application UIDs are supported" }
            }
            val uid = args[0].toInt()
            val context = RootDaemonBootstrap.context()
            rootDaemonStage("host-apk-and-splits") { RootDaemonBootstrap.validateHost(context, uid, args[1]) }
            val companion = rootDaemonStage("companion-init") { Companion(context, uid, args[1]) }
            rootDaemonStage("companion-start") { companion.start() }
            RootDiagnostics.stage("main-loop")
            Looper.loop()
        } catch (error: Throwable) {
            System.err.println("LC_ROOT bootstrap-failed ${RootDiagnostics.describe(error)}")
            exitProcess(1)
        }
    }

    private class Companion(private val context: Context, private val hostUid: Int, private val apk: String) {
        private val identity = RootCaptureProtocol.apkIdentity(apk)
        private val socket = rootDaemonStage("local-socket-bind") {
            LocalServerSocket(RootCaptureProtocol.socketName(hostUid))
        }
        private val workerThread = rootDaemonStage("worker-thread") { HandlerThread("ledger-root-ui").apply { start() } }
        private val worker = rootDaemonStage("worker-handler") { Handler(workerThread.looper) }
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
        private val provider by lazy { rootDaemonStage("provider-reflection") { RootCaptureProvider(hostUid, apk) } }
        private val providerHeartbeatInFlight = AtomicBoolean(false)
        private val health = RootDaemonHealth()
        private val displays = rootDaemonStage("display-service") {
            checkNotNull(context.getSystemService(DisplayManager::class.java))
        }
        private val lastResponsive = AtomicLong(rootDaemonStage("clock-uptime") { SystemClock.uptimeMillis() })
        private val activities = rootDaemonStage("activity-service") {
            checkNotNull(context.getSystemService(ActivityManager::class.java))
        }
        private var automation: UiAutomation? = null
        @Volatile private var connected = false
        private val detail: String get() = status().detail
        private var pendingPackage: String? = null
        private var firstEventAt = 0L
        private var deliveryInFlight = false
        private var captureAfterDelivery = false
        private val capture = Runnable { captureTree() }
        private val heartbeat = object : Runnable {
            override fun run() {
                if (stopping.get()) return
                try {
                    check(automation?.serviceInfo != null) { "UiAutomation disconnected" }
                    refreshProvider()
                } catch (error: Throwable) {
                    connected = false
                    fail("ui-heartbeat", error)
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
                scheduleForeground()
            }
        }

        fun start() {
            RootDiagnostics.stage("listener-ready")
            Thread({ serve() }, "ledger-root-control").apply { isDaemon = true; start() }
            rootDaemonStage("display-listener") { displays.registerDisplayListener(displayListener, worker) }
            timers.scheduleAtFixedRate({
                val now = SystemClock.uptimeMillis()
                if (now - lastResponsive.get() > 20000) terminate("ui-worker-watchdog: no response for 20 seconds")
                worker.post { lastResponsive.set(SystemClock.uptimeMillis()) }
            }, 5, 5, TimeUnit.SECONDS)
            worker.post {
                try {
                    health.stage("ui-automation-constructor")
                    val instance = rootDaemonStage("ui-automation-constructor") {
                        val connectionClass = Class.forName("android.app.IUiAutomationConnection")
                        val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
                        // AOSP 14/15/16 expose Context + connection. The old Looper overload
                        // is retained only for our Android 10-13 support, not a guessed fallback.
                        if (Build.VERSION.SDK_INT >= 34) {
                            UiAutomation::class.java.getConstructor(Context::class.java, connectionClass)
                                .newInstance(context, connection)
                        } else {
                            UiAutomation::class.java.getConstructor(Looper::class.java, connectionClass)
                                .newInstance(Looper.getMainLooper(), connection)
                        }
                    }
                    automation = instance
                    health.stage("ui-automation-registering")
                    rootDaemonStage("ui-automation-registering") {
                        guarded("ui-automation-registering") {
                            UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType)
                                .invoke(instance, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                        }
                    }
                    health.stage("ui-automation-events")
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
                    health.uiRegistered()
                    worker.post(heartbeat)
                } catch (error: Throwable) {
                    // AOSP throws "UiAutomationService ... already registered!" for another
                    // owner. Surface that cause; never unregister/steal that owner's service.
                    fail("ui-automation-start (another owner is not displaced)", error)
                }
            }
        }

        private fun onUiEvent(type: Int, packageName: String) {
            if (!connected || !isReady() || stopping.get()) return
            // Only debounce metadata here. Query the authenticated host after the debounce,
            // not on each content event and never on the UI callback thread.
            if (type and WINDOW_EVENTS != 0) {
                scheduleForeground()
            } else if (OrderPagePolicy.isSupportedPackage(packageName)) {
                schedule(packageName)
            }
        }

        private fun scheduleForeground() {
            if (connected && isReady() && !stopping.get()) schedule(null)
        }

        private fun schedule(packageName: String?) {
            val now = SystemClock.uptimeMillis()
            if (firstEventAt == 0L || (packageName != null && pendingPackage != null && pendingPackage != packageName)) {
                firstEventAt = now
            }
            pendingPackage = packageName
            worker.removeCallbacks(capture)
            worker.postAtTime(capture, minOf(now + DEBOUNCE_MS, firstEventAt + MAX_DEBOUNCE_MS))
        }

        private fun cancelCapture() {
            worker.removeCallbacks(capture)
            pendingPackage = null
            firstEventAt = 0
            captureAfterDelivery = false
        }

        private fun hostState() = HostScreenState.query(hostUid) {
            provider.call(HookBridgeContract.METHOD_GET_CAPTURE_STATE, null)
        }

        @Suppress("DEPRECATION")
        private fun foregroundPackage(): String? {
            val task = activities.getRunningTasks(1).firstOrNull() ?: return null
            return task.topActivity?.packageName
        }

        // A null expected package means a foreground transition, not a wildcard for UI reads.
        // No window or node access occurs before a fresh, affirmative host decision.
        private fun checkedRoot(expectedPackage: String?): AccessibilityNodeInfo? {
            if (!isReady() || hostState() != HostScreenState.AVAILABLE) return null
            val packageName = foregroundPackage() ?: return null
            if (expectedPackage != null && packageName != expectedPackage) return null
            if (!OrderPagePolicy.isSupportedPackage(packageName)) return null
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
            val expectedPackage = pendingPackage
            pendingPackage = null
            firstEventAt = 0
            if (!isReady()) return
            if (deliveryInFlight) { captureAfterDelivery = true; return }
            try {
                val generation = windowGeneration.get()
                val tree = guarded("order-tree-read") {
                    val root = checkedRoot(expectedPackage) ?: return@guarded null
                    try { UiTreeSerializer.fromAccessibilityNode(root) } finally { recycle(root) }
                } ?: return
                val packageName = tree.appPackage
                val after = checkedRoot(packageName) ?: return
                recycle(after)
                if (windowGeneration.get() != generation) return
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
                    val result = runCatching {
                        if (isReady() && generation == windowGeneration.get()) {
                            providerCall(HookBridgeContract.METHOD_ORDER_TREE, extras)
                        }
                    }
                    worker.post {
                        deliveryInFlight = false
                        if (result.isFailure) fail("order-tree-delivery", result.exceptionOrNull()!!)
                        if (captureAfterDelivery && !stopping.get()) {
                            captureAfterDelivery = false
                            scheduleForeground()
                        }
                    }
                }
            } catch (error: Throwable) {
                fail("order-tree-capture", error)
            }
        }


        private fun screenshot(packageName: String, contentHash: String): ByteArray {
            check(isReady()) { detail }
            require(OrderPagePolicy.isSupportedPackage(packageName)) { "Unsupported screenshot package" }
            require(contentHash.length == 64 && contentHash.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid expected order content hash" }
            val generation = windowGeneration.get()
            val before = checkNotNull(checkedRoot(packageName)) { "screenshot-before: screen or package changed" }
            val window = before.windowId
            val bounds = try {
                checkOrderHash(before, contentHash)
                RootCaptureWindows.screenshotBounds(checkNotNull(automation), before)
            } finally { recycle(before) }
            check(generation == windowGeneration.get() && hostState() == HostScreenState.AVAILABLE) {
                "screenshot-read: window or host-screen changed"
            }
            val bitmap = checkNotNull(automation?.takeScreenshot()) { "Root screenshot unavailable" }
            try {
                check(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= bitmap.width && bounds.bottom <= bitmap.height) {
                    "Screenshot bounds do not match the default display"
                }
                val after = checkNotNull(checkedRoot(packageName)) { "screenshot-after: screen or package changed" }
                try {
                    checkOrderHash(after, contentHash)
                    check(after.windowId == window && RootCaptureWindows.screenshotBounds(checkNotNull(automation), after) == bounds &&
                        windowGeneration.get() == generation) { "Foreground window changed during screenshot" }
                } finally { recycle(after) }
                val cropped = Bitmap.createBitmap(bitmap, bounds.left, bounds.top, bounds.width(), bounds.height())
                val bytes = try { RootScreenshotCompressor.compress(cropped) }
                    finally { if (cropped !== bitmap) cropped.recycle() }
                // Encoding may take time too. Never attach data after a foreground/lock transition.
                val finalRoot = checkNotNull(checkedRoot(packageName)) { "screenshot-encode: screen or package changed" }
                try {
                    checkOrderHash(finalRoot, contentHash)
                    check(finalRoot.windowId == window && RootCaptureWindows.screenshotBounds(checkNotNull(automation), finalRoot) == bounds &&
                        windowGeneration.get() == generation) { "Foreground window changed while encoding" }
                } finally { recycle(finalRoot) }
                check(hostState() == HostScreenState.AVAILABLE) { "host-screen: no permission to return screenshot" }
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
                val client = try { socket.accept() } catch (error: Throwable) {
                    if (!stopping.get()) fail("socket-accept (check Root Profile/SELinux restrictions)", error)
                    break
                }
                if (client.peerCredentials.uid != hostUid && client.peerCredentials.uid != 0) {
                    client.close()
                    continue
                }
                try {
                    clients.execute {
                        client.use {
                            try { handleClient(it) } catch (error: Throwable) {
                                System.err.println("LC_ROOT socket-client: ${RootDiagnostics.describe(error)}")
                            }
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    System.err.println("LC_ROOT socket-client: concurrent request limit reached")
                    client.close()
                }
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
                    val state = status()
                    running = state.running
                    replyDetail = state.detail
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
                                if (active.get()) result = runCatching { guarded("order-screenshot") { screenshot(packageName, contentHash) } }
                                done.countDown()
                            }
                            if (done.await(9, TimeUnit.SECONDS)) {
                                bytes = result?.getOrNull()
                                running = bytes != null && !stopping.get()
                                replyDetail = if (running) "截屏完成" else "截屏失败：${result?.exceptionOrNull()?.let(RootDiagnostics::describe) ?: "no result"}"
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
            output.writeUTF(RootDiagnostics.shorten(RootDiagnostics.sanitize(replyDetail), 240))
            output.writeInt(bytes?.size ?: 0)
            bytes?.let { output.write(it) }
            output.flush()
            if (command == "stop") {
                stopping.set(true)
                timers.schedule({ terminate("stop requested; UI cleanup exceeded 3 seconds") }, 3, TimeUnit.SECONDS)
                worker.post { shutdown("stop requested by authenticated peer") }
            }
        }

        private fun status() = health.status(SystemClock.uptimeMillis(), lastResponsive.get(), stopping.get())
        private fun isReady() = health.isRunning(SystemClock.uptimeMillis(), lastResponsive.get(), stopping.get())

        private fun fail(stage: String, error: Throwable) {
            val description = RootDiagnostics.describe(error)
            health.fail(stage, description)
            System.err.println("LC_ROOT failed $stage: $description")
            // Never synchronously re-enter a wedged provider from an error handler.
            if (providerHeartbeatInFlight.compareAndSet(false, true)) deliveries.execute {
                try { sendHeartbeat(false) } catch (failure: Throwable) {
                    System.err.println("LC_ROOT failure-heartbeat: ${RootDiagnostics.describe(failure)}")
                } finally { providerHeartbeatInFlight.set(false) }
            }
        }

        private fun refreshProvider() {
            if (!providerHeartbeatInFlight.compareAndSet(false, true)) return
            val slow = timers.schedule({
                System.err.println("LC_ROOT provider-handshake waiting >15 seconds; listener remains available, Root Profile/SELinux may restrict Binder")
            }, 15, TimeUnit.SECONDS)
            deliveries.execute {
                try {
                    RootDaemonBootstrap.validateHost(context, hostUid, apk)
                    check(RootCaptureProtocol.apkIdentity(apk) == identity) { "Host APK changed" }
                    val state = hostState()
                    if (state == HostScreenState.DISABLED) {
                        worker.post { shutdown("capture disabled by host") }
                        return@execute
                    }
                    sendHeartbeat(true)
                    worker.post {
                        if (connected && !stopping.get()) {
                            health.heartbeatSucceeded(SystemClock.uptimeMillis())
                            if (state == HostScreenState.BLOCKED) cancelCapture() else scheduleForeground()
                        }
                    }
                } catch (error: Throwable) {
                    fail("provider-handshake-or-heartbeat", error)
                } finally {
                    slow.cancel(false)
                    providerHeartbeatInFlight.set(false)
                }
            }
        }

        private fun sendHeartbeat(ok: Boolean) {
            providerCall(HookBridgeContract.METHOD_ROOT_HEARTBEAT, Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, ok && connected && !stopping.get())
                val summary = RootDiagnostics.shorten(RootDiagnostics.sanitize(detail), 240)
                putString(HookBridgeContract.EXTRA_RAW_PAYLOAD, summary)
                if (!ok) putString(HookBridgeContract.RESULT_ERROR, summary)
                putLong(HookBridgeContract.EXTRA_CAPTURED_AT_MS, System.currentTimeMillis())
            })
        }

        private fun providerCall(method: String, extras: Bundle?): Bundle {
            val result = provider.call(method, extras)
            check(result.getBoolean(HookBridgeContract.RESULT_OK, false)) { "Root provider rejected $method" }
            // Provider error text can contain payload/config values. Never append it to diagnostics.
            return result
        }

        private fun <T> guarded(stage: String = "ui-operation", block: () -> T): T {
            val deadline = timers.schedule({ terminate("$stage exceeded 15 seconds") }, 15, TimeUnit.SECONDS)
            try { return block() } finally { deadline.cancel(false) }
        }

        private fun terminate(reason: String): Nothing {
            health.fail("watchdog", reason)
            System.err.println("LC_ROOT terminating: ${RootDiagnostics.sanitize(reason)}; ${RootDiagnostics.sanitize(detail)}")
            System.err.flush()
            exitProcess(70)
        }

        private fun shutdown(reason: String) {
            System.err.println("LC_ROOT shutdown: ${RootDiagnostics.sanitize(reason)}")
            stopping.set(true)
            connected = false
            worker.removeCallbacksAndMessages(null)
            cleanup("socket-close") { socket.close() }
            cleanup("display-unregister") { displays.unregisterDisplayListener(displayListener) }
            timers.schedule({ terminate("shutdown cleanup exceeded 3 seconds") }, 3, TimeUnit.SECONDS)
            cleanup("ui-automation-disconnect") {
                automation?.setOnAccessibilityEventListener(null)
                if (health.uiRegistered) automation?.let { UiAutomation::class.java.getMethod("disconnect").invoke(it) }
            }
            exitProcess(0)
        }

        private inline fun cleanup(stage: String, block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                System.err.println("LC_ROOT $stage: ${RootDiagnostics.describe(error)}")
            }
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
