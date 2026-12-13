package top.jwyihao.ledgercapture.capture

import org.junit.Assert.*
import org.junit.Test

class RootDaemonHealthTest {
    @Test fun providerStartupCanRemainPendingWithoutPretendingDaemonIsDeadOrHealthy() {
        val health = RootDaemonHealth()
        health.uiRegistered()
        val waiting = health.status(now = 120000L, workerResponsiveAt = 119999L, stopping = false)
        assertFalse(waiting.running)
        assertEquals("LC_STARTING provider-handshake", waiting.detail)
        health.heartbeatSucceeded(120001L)
        assertTrue(health.status(120002L, 120002L, false).running)
    }

    @Test fun uiRegistrationAloneAndHeartbeatAloneAreNotReady() {
        val uiOnly = RootDaemonHealth().apply { uiRegistered() }
        assertFalse(uiOnly.status(10L, 10L, false).running)
        val heartbeatOnly = RootDaemonHealth().apply { heartbeatSucceeded(10L) }
        assertFalse(heartbeatOnly.status(11L, 11L, false).running)
    }

    @Test fun previouslyHealthyDaemonNeverReturnsStaleHealthyStatus() {
        val health = RootDaemonHealth().apply { uiRegistered(); heartbeatSucceeded(1000L) }
        val stalledWorker = health.status(21001L, 1000L, false)
        assertFalse(stalledWorker.running)
        assertTrue(stalledWorker.detail.contains("ui-worker"))
        val stalledProvider = health.status(46001L, 46001L, false)
        assertFalse(stalledProvider.running)
        assertTrue(stalledProvider.detail.contains("provider-heartbeat"))
        assertFalse(health.status(1001L, 1001L, true).running)
    }

    @Test fun frameworkFailureRetainsStageAndUnderlyingCauseUntilSuccessfulHeartbeat() {
        val health = RootDaemonHealth().apply { uiRegistered(); heartbeatSucceeded(1000L) }
        health.fail("ui-automation-registering", "SecurityException: permission denied (errno 13)")
        val failed = health.status(1001L, 1001L, false)
        assertFalse(failed.running)
        assertEquals("LC_FAILED ui-automation-registering: SecurityException: permission denied (errno 13)", failed.detail)
        health.heartbeatSucceeded(1002L)
        assertTrue(health.status(1003L, 1003L, false).running)
    }

    @Test fun releaseFailureCannotMaskProviderFailureIncludingLinkageErrors() {
        val original = LinkageError("provider ABI mismatch")
        val cleanup = SecurityException("release denied")
        val thrown = runCatching {
            withRootProviderReference(release = { throw cleanup }) { throw original }
        }.exceptionOrNull()
        assertSame(original, thrown)
        assertArrayEquals(arrayOf<Throwable>(cleanup), original.suppressed)
    }

    @Test fun successfulProviderCallStillReportsReleaseFailureAndReleasesExactlyOnce() {
        val cleanup = SecurityException("release denied")
        var releases = 0
        val thrown = runCatching {
            withRootProviderReference(release = { releases++; throw cleanup }) { "ok" }
        }.exceptionOrNull()
        assertSame(cleanup, thrown)
        assertEquals(1, releases)
    }

    @Test fun providerFailureReleasesReferenceEvenWhenActionThrowsAnError() {
        var released = false
        val original = NoSuchMethodError("unsupported vendor provider ABI")
        val thrown = runCatching {
            withRootProviderReference(release = { released = true }) { throw original }
        }.exceptionOrNull()
        assertSame(original, thrown)
        assertTrue(released)
    }

    @Test fun bootstrapErrorRetainsFrameworkCallSiteInsteadOfOnlyTheOuterStage() {
        val cause = IllegalStateException("ApplicationSharedMemory not initialized").apply {
            stackTrace = arrayOf(
                StackTraceElement("com.android.internal.os.ApplicationSharedMemory", "getInstance", "Private.java", 69),
                StackTraceElement("android.view.WindowManagerGlobal", "getWindowManagerService", "Private.java", 226),
                StackTraceElement("android.app.KeyguardManager", "<init>", "Private.java", 650),
            )
        }
        val error = IllegalStateException("Root stage companion-init failed", cause)
        val detail = RootDiagnostics.describe(error)
        assertTrue("ApplicationSharedMemory not initialized" in detail)
        assertTrue("WindowManagerGlobal.getWindowManagerService:226" in detail)
        assertTrue("KeyguardManager.<init>:650" in detail)
        assertFalse("Private.java" in detail)
    }
}
