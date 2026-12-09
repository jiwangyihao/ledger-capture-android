package top.jwyihao.ledgercapture.capture

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class RootLaunchTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun fixture(name: String, body: String): File = temporary.newFile(name).apply {
        writeText(body)
        check(setExecutable(true))
    }

    private fun run(attempt: RootLaunch, executable: File, deadline: Long = System.currentTimeMillis() / 1000 + 10): RootShell.Output {
        // Simulates only the su executable boundary. The production payload/supervisor is unchanged.
        val tools = temporary.newFolder()
        File(tools, "id").apply { writeText("#!/bin/sh\nprintf '0\\n'\n"); check(setExecutable(true)) }
        return RootShell.run(attempt.command(10001, "apk with 'quotes'.apk", deadline,
            RootLaunch.Tools(executable.path, "/system/bin")), 4, 4096, detachedLaunch = true,
            start = { args -> ProcessBuilder("/bin/sh", "-c", args[2]).apply {
                environment()["PATH"] = "${tools.path}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            }.start() }).also(attempt::record)
    }

    private fun awaitExit(attempt: RootLaunch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && !attempt.evidence().contains("supervisor_exit=")) Thread.sleep(10)
        assertTrue("Supervisor did not retain its exit: ${attempt.evidence()}", attempt.evidence().contains("supervisor_exit="))
    }

    @Test fun `root grant does not hide child exec failure before main`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-one")
        val brokenInterpreter = fixture("broken-app-process", "#!/missing-interpreter-for-ledger-test\n")
        val output = run(attempt, brokenInterpreter)
        assertTrue(attempt.rootObserved(output))
        awaitExit(attempt)
        val evidence = attempt.evidence()
        assertTrue(evidence, evidence.contains("daemon_exit=127"))
        assertTrue(evidence, evidence.contains("supervisor_exit=127"))
        assertTrue(evidence, evidence.contains("not found") || evidence.contains("required file not found"))
    }

    @Test fun `production supervisor preserves daemon exit and fully quoted classpath`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-two")
        val executable = fixture("app process", """
            #!/bin/sh
            [ "${'$'}CLASSPATH" = "${'$'}5" ] || exit 43
            [ "${'$'}4" = 10001 ] || exit 44
            printf 'LC_ROOT bootstrap_failed EACCES\n' >&2
            exit 42
        """.trimIndent())
        val output = run(attempt, executable)
        assertTrue(attempt.rootObserved(output))
        awaitExit(attempt)
        val evidence = attempt.evidence()
        assertTrue(evidence, evidence.contains("daemon_exit=42"))
        assertTrue(evidence, evidence.contains("supervisor_exit=42"))
        assertTrue(evidence, evidence.contains("bootstrap_failed EACCES"))
    }

    @Test fun `daemon survives successful su parent exit and supervisor retains later failure`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-detached")
        val release = File(temporary.root, "release-detached-child")
        val executable = fixture("detached-app-process", "#!/bin/sh\n" +
            "while [ ! -f ${RootShell.quote(release.path)} ]; do sleep 0.01; done\n" +
            "printf 'late-bootstrap-failure\\n' >&2\nexit 29\n")
        try {
            val output = run(attempt, executable)
            assertTrue(output.diagnostic(), output.successful)
            assertTrue(attempt.rootObserved(output))
            assertFalse(attempt.hasExited())
        } finally {
            release.writeText("release")
        }
        awaitExit(attempt)
        assertTrue(attempt.evidence().contains("daemon_exit=29"))
        assertTrue(attempt.evidence().contains("supervisor_exit=29"))
        assertTrue(attempt.evidence().contains("late-bootstrap-failure"))
    }

    @Test fun `missing app process is explicit even after root grant`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-three")
        val output = run(attempt, File(temporary.root, "missing-app-process"))
        assertTrue(attempt.rootObserved(output))
        assertEquals(126, output.exitCode)
        assertFalse(output.successful)
        assertTrue(output.stderr.contains("missing or not executable"))
        assertFalse(attempt.hasExited())
    }

    @Test fun `late authorization cannot launch a daemon`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-four")
        val started = File(temporary.root, "unexpected-child")
        val executable = fixture("late-app-process", "#!/bin/sh\ntouch ${RootShell.quote(started.path)}\n")
        val output = run(attempt, executable, System.currentTimeMillis() / 1000 - 1)
        assertTrue(attempt.rootObserved(output))
        assertEquals(124, output.exitCode)
        assertTrue(output.stderr.contains("authorization_deadline_exceeded"))
        assertFalse(started.exists())
    }

    @Test fun `new attempt cannot inherit previous pid stderr or exit`() {
        val root = temporary.newFolder()
        val previous = RootLaunch.create(root, "old-apk")
        run(previous, fixture("old-app-process", "#!/bin/sh\nprintf 'old-bootstrap-failure\\n' >&2\nexit 42\n"))
        awaitExit(previous)
        val next = RootLaunch.create(root, "new-apk")
        assertFalse(next.hasExited())
        assertFalse(next.evidence().contains("old-bootstrap-failure"))
        assertFalse(next.evidence().contains("daemon_pid="))
        assertFalse(next.evidence().contains("daemon_exit="))
    }

    @Test fun `old launcher and changed APK allow recovery but current denial is latched`() {
        assertTrue(RootLaunch.shouldAttempt(null, "new-apk")) // old boolean-only latch
        assertTrue(RootLaunch.shouldAttempt("old-launcher:new-apk", "new-apk"))
        assertTrue(RootLaunch.shouldAttempt(RootLaunch.attemptKey("old-apk"), "new-apk"))
        assertFalse(RootLaunch.shouldAttempt(RootLaunch.attemptKey("new-apk"), "new-apk"))
    }

    @Test fun `bootstrap stderr flood is bounded without changing real daemon exit`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-flood")
        val executable = fixture("flood-app-process", "#!/bin/sh\nhead -c 65536 /dev/zero | tr '\\000' x >&2\n" +
            "printf '\\nLC_ROOT late-fatal EACCES\\n' >&2\nexit 37\n")
        run(attempt, executable)
        awaitExit(attempt)
        assertTrue(attempt.evidence().contains("daemon_exit=37"))
        assertTrue(File(attempt.directory, "stderr").length() <= RootDiagnostics.LIMIT)
        assertTrue(File(attempt.directory, "stderr-tail").length() <= 4096)
        assertTrue(attempt.evidence().contains("late-fatal EACCES"))
    }
}
