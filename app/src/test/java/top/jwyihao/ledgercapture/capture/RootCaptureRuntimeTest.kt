package top.jwyihao.ledgercapture.capture

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RootCaptureRuntimeTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    // Replay the persisted, disconnected state. No call to ensureRunning or to su.
    private fun selectAttempt(identity: String): RootLaunch {
        val launch = RootLaunch.create(File(context.filesDir, "root-launch"), identity)
        context.getSharedPreferences("root_capture_runtime", Context.MODE_PRIVATE).edit()
            .putString("launcher_attempt_key", launch.key)
            .putString("launcher_attempt_id", launch.attempt)
            .putString("launcher_attempt_apk", identity)
            .putBoolean("root_granted", true)
            .commit()
        return launch
    }

    @Test fun disconnectedCardAndDialogKeepTheSameFailureAndRealLastBytes() = runBlocking {
        val identity = RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir)
        val launch = selectAttempt(identity)
        File(launch.directory, "status").writeText("supervisor_pid=839\ndaemon_pid=855\ndaemon_exit=1\nsupervisor_exit=1\n")
        launch.record(RootShell.Output("LC_ROOT uid=0 attempt=${launch.attempt}\nLC_ROOT context=u:r:ksu:s0".toByteArray(), "", 0))
        File(launch.directory, "stderr").writeText("LC_ROOT identity boot\n".repeat(100) +
            "LC_ROOT bootstrap-failed IllegalStateException: stage failed\n" + "frame detail\n".repeat(250))
        File(launch.directory, "stderr-tail").writeText("tail frame\n".repeat(320) +
            "Caused by: SecurityException: denied token=sample-private\nlast line from daemon")
        val state = RootCaptureRuntime.inspect(context)
        assertTrue(state.rootGranted)
        assertFalse(state.running)
        val dialog = RootCaptureRuntime.diagnostics(context)
        for (text in listOf(state.detail, dialog)) {
            for (part in listOf("daemon_exit=1", "supervisor_exit=1", "su/shell_exit=0", "stage failed",
                "SecurityException: denied", "last line from daemon")) assertTrue(part, part in text)
            assertFalse("sample-private" in text)
        }
        assertTrue(state.detail.indexOf("stage failed") < state.detail.indexOf("socket:"))
        assertEquals(1, Regex(launch.attempt).findAll(dialog).count())
    }

    @Test fun previousApkAndPreviousRetryNeverSupplyAnErrorForAnEmptyCurrentAttempt() = runBlocking {
        val old = selectAttempt("previous-apk")
        File(old.directory, "stderr").writeText("old launch failure")
        assertFalse(RootCaptureRuntime.inspect(context).rootGranted)
        assertFalse("old launch failure" in RootCaptureRuntime.diagnostics(context))
        val current = selectAttempt(RootCaptureProtocol.apkIdentity(context.applicationInfo.sourceDir))
        File(current.directory, "daemon-exit").writeText("17\n")
        val card = RootCaptureRuntime.inspect(context).detail
        assertTrue("daemon_exit=17" in card && "stderr/stdout：未捕获输出" in card)
        assertFalse("old launch failure" in card)
    }
}
