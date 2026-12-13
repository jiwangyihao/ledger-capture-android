package top.jwyihao.ledgercapture.capture

import android.app.KeyguardManager
import android.content.Context
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import top.jwyihao.ledgercapture.bridge.HookBridgeContract

/** A lock is not a request to stop the daemon. No positive answer is cached between reads. */
internal enum class HostScreenState {
    DISABLED, BLOCKED, AVAILABLE;

    companion object {
        private const val MAX_SAMPLE_AGE_NS = 1_000_000_000L

        // Only the normally bound host may construct KeyguardManager. On Android 16 QPR1 its
        // WindowManagerGlobal path can depend on the shared region installed by bindApplication.
        fun sample(context: Context, enabled: Boolean): HostScreenState {
            if (!enabled) return DISABLED
            val power = checkNotNull(context.getSystemService(PowerManager::class.java)) { "host-power-service" }
            if (!power.isInteractive) return BLOCKED
            val keyguard = checkNotNull(context.getSystemService(KeyguardManager::class.java)) { "host-keyguard-service" }
            return if (keyguard.isKeyguardLocked || keyguard.isDeviceLocked) BLOCKED else AVAILABLE
        }

        fun reply(context: Context, enabled: Boolean): Bundle {
            val sampledAt = SystemClock.elapsedRealtimeNanos()
            val state = sample(context, enabled)
            return Bundle().apply {
                putBoolean(HookBridgeContract.RESULT_OK, true)
                putInt(HookBridgeContract.EXTRA_HOST_UID, Process.myUid())
                putLong(HookBridgeContract.EXTRA_SCREEN_SAMPLED_NS, sampledAt)
                putBoolean(HookBridgeContract.EXTRA_ENABLED, state != DISABLED)
                putBoolean(HookBridgeContract.EXTRA_SCREEN_AVAILABLE, state == AVAILABLE)
            }
        }

        inline fun query(hostUid: Int, request: () -> Bundle): HostScreenState {
            val requestedAt = SystemClock.elapsedRealtimeNanos()
            val reply = try {
                request()
            } catch (error: Exception) {
                throw IllegalStateException("host-screen IPC failed", error)
            }
            return verify(reply, hostUid, requestedAt, SystemClock.elapsedRealtimeNanos())
        }

        /** Boot-relative elapsed time includes sleep and is shared across the two processes. */
        fun verify(reply: Bundle, hostUid: Int, requestedAt: Long, receivedAt: Long): HostScreenState {
            check(reply.getBoolean(HookBridgeContract.RESULT_OK)) { "host-screen-query rejected" }
            check(reply.getInt(HookBridgeContract.EXTRA_HOST_UID, -1) == hostUid) { "host-screen UID mismatch" }
            val sampledAt = reply.getLong(HookBridgeContract.EXTRA_SCREEN_SAMPLED_NS, -1L)
            check(sampledAt in requestedAt..receivedAt && receivedAt - sampledAt <= MAX_SAMPLE_AGE_NS) {
                "host-screen sample missing or expired"
            }
            check(reply.containsKey(HookBridgeContract.EXTRA_ENABLED) &&
                reply.containsKey(HookBridgeContract.EXTRA_SCREEN_AVAILABLE)) { "host-screen reply incomplete" }
            if (!reply.getBoolean(HookBridgeContract.EXTRA_ENABLED)) return DISABLED
            return if (reply.getBoolean(HookBridgeContract.EXTRA_SCREEN_AVAILABLE)) AVAILABLE else BLOCKED
        }
    }
}
