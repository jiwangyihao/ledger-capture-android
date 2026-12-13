package top.jwyihao.ledgercapture.capture

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import top.jwyihao.ledgercapture.config.SecureConfigStore
import java.util.concurrent.atomic.AtomicLong

data class AutomaticCaptureState(
    val rootGranted: Boolean? = null,
    val running: Boolean = false,
    val detail: String = "检测中",
)

/** Owns the host side only; the Root companion survives ordinary app process reclamation. */
class AutomaticCaptureController(context: Context, private val configStore: SecureConfigStore) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimeLock = Mutex()
    private val mutableState = MutableStateFlow(AutomaticCaptureState())
    val state: StateFlow<AutomaticCaptureState> = mutableState.asStateFlow()
    private val lastHookWake = AtomicLong(0L)

    fun isEnabled(): Boolean = configStore.isAutomaticCaptureEnabled()

    fun start() {
        if (isEnabled()) ensureRunning() else refresh()
    }

    suspend fun awaitStarted() {
        runtimeLock.withLock {
            if (isEnabled()) publish(RootCaptureRuntime.ensureRunning(context))
        }
    }

    fun setEnabled(enabled: Boolean) {
        configStore.setAutomaticCaptureEnabled(enabled)
        scope.launch {
            runtimeLock.withLock {
                if (isEnabled()) publish(RootCaptureRuntime.ensureRunning(context))
                else {
                    RootCaptureRuntime.stop(context)
                    publish(RootCaptureRuntime.inspect(context))
                }
            }
        }
    }

    /** Status refresh never requests su again or repeatedly prompts for KSU authorization. */
    fun refresh() {
        scope.launch { runtimeLock.withLock { publish(RootCaptureRuntime.inspect(context)) } }
    }

    /** Explicit user action; automatic status refresh must never reopen a su prompt. */
    fun retryRoot() {
        scope.launch { runtimeLock.withLock {
            if (isEnabled()) {
                mutableState.value = mutableState.value.copy(running = false, detail = "正在重试 Root 启动；等待授权和进程握手")
                publish(RootCaptureRuntime.retry(context))
            }
        } }
    }

    fun onHookEvent() {
        if (!isEnabled()) return
        val now = SystemClock.elapsedRealtime()
        val before = lastHookWake.get()
        if (before != 0L && now - before < 3_000L) return
        if (lastHookWake.compareAndSet(before, now)) ensureRunning()
    }

    fun onRootHeartbeat(error: String?) {
        if (isEnabled()) mutableState.value = AutomaticCaptureState(
            rootGranted = true,
            running = error.isNullOrBlank(),
            detail = if (error.isNullOrBlank()) "Root 伴生采集运行中；等待订单页面" else "Root 采集异常: ${RootDiagnostics.shorten(RootDiagnostics.sanitize(error), 240)}",
        )
    }

    fun recordCaptureError(error: String) {
        mutableState.value = mutableState.value.copy(detail = "最近采集异常: ${error.take(180)}")
    }

    private fun ensureRunning() {
        scope.launch { runtimeLock.withLock {
            if (isEnabled()) publish(RootCaptureRuntime.ensureRunning(context))
        } }
    }

    private fun publish(state: RootCaptureState) {
        mutableState.value = AutomaticCaptureState(
            rootGranted = state.rootGranted,
            running = isEnabled() && state.running,
            detail = if (isEnabled()) state.detail else "无感订单采集已关闭",
        )
    }
}
