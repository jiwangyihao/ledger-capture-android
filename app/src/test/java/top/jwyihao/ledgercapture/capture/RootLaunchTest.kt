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

    private fun run(
        attempt: RootLaunch,
        executable: File,
        deadline: Long = System.currentTimeMillis() / 1000 + 10,
        apk: File = File(temporary.root, "apk with 'quotes' & \$flags.apk").apply { createNewFile() },
    ): RootShell.Output {
        // Simulates only the su executable boundary. The production payload/supervisor is unchanged.
        val tools = temporary.newFolder()
        File(tools, "id").apply { writeText("#!/bin/sh\nprintf '0\\n'\n"); check(setExecutable(true)) }
        return RootShell.run(attempt.command(10001, apk.path, deadline,
            RootLaunch.Tools(executable.path, "/system/bin")), 4, 4096, detachedLaunch = true,
            start = { args -> ProcessBuilder("/bin/sh", "-c", args[2]).apply {
                environment()["PATH"] = "${tools.path}:${System.getenv("PATH") ?: "/usr/bin:/bin"}"
            }.start() }).also(attempt::record)
    }

    private fun awaitExit(attempt: RootLaunch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline && !attempt.hasExited()) Thread.sleep(10)
        assertTrue("Supervisor did not retain its exit: ${attempt.evidence()}", attempt.hasExited())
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
            [ "${'$'}3" = top.jwyihao.ledgercapture.capture.RootCaptureDaemon ] || exit 45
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

    @Test fun `successful shell then delayed exit one surfaces the real cause before socket metadata`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk-live")
        val release = File(temporary.root, "release")
        val app = fixture("slow-failure", """
            #!/bin/sh
            while [ ! -e ${RootShell.quote(release.path)} ]; do sleep 0.01; done
            for i in ${'$'}(seq 1 50); do echo "LC_ROOT identity status ${'$'}i" >&2; done
            echo 'LC_ROOT bootstrap-failed IllegalStateException: bootstrap failure' >&2
            for i in ${'$'}(seq 1 900); do echo "    at caller.frame${'$'}i(File.kt:15)" >&2; done
            echo 'Caused by: SecurityException: EACCES denied' >&2
            for i in ${'$'}(seq 1 800); do echo "    at inner.frame${'$'}i(File.kt:19)" >&2; done
            echo 'last diagnostic frame' >&2
            exit 1
        """.trimIndent())
        try {
            val output = run(attempt, app)
            assertTrue(output.successful && attempt.rootObserved(output))
        } finally {
            release.createNewFile()
        }
        awaitExit(attempt)
        val card = attempt.evidence(expanded = false)
        for (part in listOf("su/shell_exit=0", "daemon_exit=1", "supervisor_exit=1", "bootstrap failure",
            "Caused by: SecurityException: EACCES denied", "last diagnostic frame")) {
            assertTrue(card, part in card)
        }
        assertFalse(attempt.attempt in card)
        assertTrue(card.length < 600)
    }

    @Test fun `stdout only and silent failures are not misattributed to su or previous attempts`() {
        val root = temporary.newFolder()
        val first = RootLaunch.create(root, "apk")
        run(first, fixture("stdout-only", "#!/bin/sh\necho 'ART failed before main'\nexit 1\n"))
        awaitExit(first)
        val card = first.evidence(expanded = false)
        assertTrue(card, "daemon stdout: ART failed before main" in card)
        assertTrue(card, "stderr：未捕获输出" in card)
        val second = RootLaunch.create(root, "apk")
        run(second, fixture("silent", "#!/bin/sh\nexit 1\n"))
        awaitExit(second)
        val silent = second.evidence(expanded = false)
        assertTrue(silent, "daemon_exit=1" in silent && "stderr/stdout：未捕获输出" in silent)
        assertFalse("ART failed" in silent)
    }

    @Test fun `sensitive native output is scrubbed before storage in both streams`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk")
        val app = fixture("sensitive-errors", """
            #!/bin/sh
            echo 'SecurityException: denied Authorization: Bearer sample-private-auth' >&2
            echo '{"hmac_secret_b64u":"sample-private-key"}' >&2
            echo 'password="sample-private-with spaces"'
            echo 'https://private.invalid/path?token=sample-private-url'
            echo 'last stderr diagnostic' >&2
            exit 7
        """.trimIndent())
        run(attempt, app)
        awaitExit(attempt)
        for (file in attempt.directory.listFiles()!!) {
            val stored = file.readText()
            assertFalse(file.name, "sample-private" in stored || "private.invalid" in stored)
        }
        val card = attempt.evidence(expanded = false)
        assertTrue("SecurityException: denied" in card && "last stderr diagnostic" in card)
    }

    @Test fun `inaccessible base apk fails before child launch with real shell evidence`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk")
        val output = run(attempt, fixture("unreachable", "#!/bin/sh\nexit 0\n"), apk = File(temporary.root, "absent.apk"))
        assertEquals(66, output.exitCode)
        val card = attempt.evidence(expanded = false)
        assertTrue(card, "CLASSPATH" in card && "su/shell_exit=66" in card)
        assertFalse("daemon_exit=" in card)
    }

    @Test fun `normal child exits cleanly without fabricated errors`() {
        val attempt = RootLaunch.create(temporary.newFolder(), "apk")
        val output = run(attempt, fixture("clean", "#!/bin/sh\necho 'LC_ROOT listener-ready' >&2\nexit 0\n"))
        awaitExit(attempt)
        assertTrue(output.successful)
        val report = attempt.evidence()
        assertTrue(report, "daemon_exit=0" in report && "supervisor_exit=0" in report && "listener-ready" in report)
    }
}
