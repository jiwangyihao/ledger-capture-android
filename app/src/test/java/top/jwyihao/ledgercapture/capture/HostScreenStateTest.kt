package top.jwyihao.ledgercapture.capture

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import top.jwyihao.ledgercapture.bridge.HookBridgeContract

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34, 35], application = Application::class)
class HostScreenStateTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val uid get() = Process.myUid()

    private fun query(enabled: Boolean = true) = HostScreenState.query(uid) {
        HostScreenState.reply(context, enabled)
    }

    @Test fun eachReadChecksInteractiveKeyguardAndDeviceLockIndependently() {
        val power = shadowOf(context.getSystemService(PowerManager::class.java))
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        power.setIsInteractive(true)
        keyguard.setKeyguardLocked(false)
        keyguard.setIsDeviceLocked(false)
        assertEquals(HostScreenState.AVAILABLE, query())
        keyguard.setKeyguardLocked(true)
        assertEquals(HostScreenState.BLOCKED, query())
        keyguard.setKeyguardLocked(false)
        keyguard.setIsDeviceLocked(true)
        assertEquals(HostScreenState.BLOCKED, query())
        keyguard.setIsDeviceLocked(false)
        power.setIsInteractive(false)
        assertEquals(HostScreenState.BLOCKED, query())
        assertEquals(HostScreenState.DISABLED, query(enabled = false))
        power.setIsInteractive(true)
        assertEquals(HostScreenState.AVAILABLE, query())
    }

    private fun allowedReply() = Bundle().apply {
        putBoolean(HookBridgeContract.RESULT_OK, true)
        putInt(HookBridgeContract.EXTRA_HOST_UID, uid)
        putLong(HookBridgeContract.EXTRA_SCREEN_SAMPLED_NS, 100L)
        putBoolean(HookBridgeContract.EXTRA_ENABLED, true)
        putBoolean(HookBridgeContract.EXTRA_SCREEN_AVAILABLE, true)
    }

    @Test fun rejectsOldFutureAndExpiredSamplesEvenWhenMarkedAvailable() {
        assertEquals(HostScreenState.AVAILABLE, HostScreenState.verify(allowedReply(), uid, 99, 101))
        for ((start, end) in listOf(101L to 102L, 1L to 99L, 99L to 1_000_000_101L)) {
            assertThrows(IllegalStateException::class.java) { HostScreenState.verify(allowedReply(), uid, start, end) }
        }
    }

    @Test fun missingReplyFieldsNegativeReceiptAndWrongUidNeverAuthorizeARead() {
        for (key in allowedReply().keySet()) {
            val partial = allowedReply().apply { remove(key) }
            assertThrows(IllegalStateException::class.java) { HostScreenState.verify(partial, uid, 99, 101) }
        }
        val rejected = allowedReply().apply { putBoolean(HookBridgeContract.RESULT_OK, false) }
        assertThrows(IllegalStateException::class.java) { HostScreenState.verify(rejected, uid, 99, 101) }
        assertThrows(IllegalStateException::class.java) { HostScreenState.verify(allowedReply(), uid + 1, 99, 101) }
    }

    @Test fun binderFailureAfterSuccessDoesNotReusePermissionOrLoseCause() {
        assertEquals(HostScreenState.AVAILABLE, HostScreenState.verify(allowedReply(), uid, 99, 101))
        val transport = RemoteException("provider disconnected")
        val error = assertThrows(IllegalStateException::class.java) {
            HostScreenState.query(uid) { throw transport }
        }
        assertTrue(error.message.orEmpty().contains("host-screen IPC"))
        assertSame(transport, error.cause)
    }

    @Test fun providerMustBelongToTheInstalledHostAndCurrentApk() {
        val apk = "/test/host/base.apk"
        val hostUid = uid
        fun owner() = ProviderInfo().apply {
            authority = HookBridgeContract.PROVIDER_AUTHORITY
            packageName = HookBridgeContract.HOST_PACKAGE
            applicationInfo = ApplicationInfo().apply {
                uid = hostUid
                sourceDir = apk
                packageName = HookBridgeContract.HOST_PACKAGE
            }
        }
        requireHostProvider(owner(), hostUid, apk)
        val invalid = listOf(null, owner().apply { authority = "other.bridge" },
            owner().apply { packageName = "other.app" }, owner().apply { applicationInfo.uid++ },
            owner().apply { applicationInfo.sourceDir = "/test/old/base.apk" },
            owner().apply { applicationInfo.packageName = "other.app" })
        for (entry in invalid) {
            assertThrows(IllegalStateException::class.java) { requireHostProvider(entry, hostUid, apk) }
        }
    }
}
