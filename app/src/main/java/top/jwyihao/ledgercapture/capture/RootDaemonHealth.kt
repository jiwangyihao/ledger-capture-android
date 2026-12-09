package top.jwyihao.ledgercapture.capture

/** Socket liveness is independent of framework/provider readiness. All times are monotonic. */
internal class RootDaemonHealth {
    data class Status(val running: Boolean, val detail: String)

    @Volatile var uiRegistered = false
        private set
    @Volatile private var phase = "listener-ready"
    @Volatile private var failure: String? = null
    @Volatile private var lastHeartbeat: Long? = null

    fun stage(name: String) { phase = name }
    fun uiRegistered() { uiRegistered = true; phase = "provider-handshake" }
    fun heartbeatSucceeded(now: Long) { lastHeartbeat = now; failure = null; phase = "heartbeat-ready" }
    fun fail(stage: String, description: String) { failure = "LC_FAILED $stage: $description" }

    fun status(now: Long, workerResponsiveAt: Long, stopping: Boolean): Status {
        if (stopping) return Status(false, "LC_STOPPING 自动采集已关闭")
        failure?.let { return Status(false, it) }
        val heartbeat = lastHeartbeat
        if (!uiRegistered || heartbeat == null) return Status(false, "LC_STARTING $phase")
        if (now - workerResponsiveAt > 20000L) return Status(false, "LC_FAILED ui-worker: 工作线程超过 20 秒无响应")
        if (now - heartbeat > 45000L) return Status(false, "LC_FAILED provider-heartbeat: 超过 45 秒未确认")
        return Status(true, "自动采集监听中 (listener/ui/provider/heartbeat ready)")
    }

    fun isRunning(now: Long, workerResponsiveAt: Long, stopping: Boolean): Boolean {
        val heartbeat = lastHeartbeat ?: return false
        return !stopping && uiRegistered && failure == null &&
            now - workerResponsiveAt <= 20000L && now - heartbeat <= 45000L
    }
}

/** A failed release must not replace the actual Binder/provider failure. */
internal inline fun <T> withRootProviderReference(release: () -> Unit, block: () -> T): T {
    var failure: Throwable? = null
    try {
        return block()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            release()
        } catch (error: Throwable) {
            if (failure == null) throw error
            if (failure !== error) failure.addSuppressed(error)
        }
    }
}
