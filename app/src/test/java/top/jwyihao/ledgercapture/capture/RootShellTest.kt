package top.jwyihao.ledgercapture.capture

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.InvocationTargetException

class RootShellTest {
    private fun run(command: String, timeout: Long = 3, limit: Int = 4096) = RootShell.run(
        command, timeout, limit, detachedLaunch = true,
        start = { args -> ProcessBuilder("/bin/sh", "-c", args[2]).start() },
    )

    @Test fun `nonzero su status retains stderr and root observation separately`() {
        val output = run("printf 'LC_ROOT uid=0\\n'; printf 'permission denied EACCES\\n' >&2; exit 23")
        assertEquals(23, output.exitCode)
        assertFalse(output.successful)
        assertEquals("LC_ROOT uid=0\n", output.stdout.toString(Charsets.UTF_8))
        assertTrue(output.diagnostic().contains("su/shell_exit=23"))
        assertTrue(output.stderr.contains("EACCES"))
    }

    @Test fun `stderr flood drains without hiding real failure`() {
        val output = run("head -c 65536 /dev/zero | tr '\\000' x >&2; exit 19")
        assertEquals(19, output.exitCode)
        assertFalse(output.timedOut)
        assertTrue(output.stderr.length <= RootDiagnostics.LIMIT)
    }

    @Test fun `deadline retains observed root and stderr instead of throwing them away`() {
        val output = run("printf 'LC_ROOT uid=0\\n'; printf 'authorization returned\\n' >&2; exec sleep 3", timeout = 1)
        assertTrue(output.timedOut)
        assertFalse(output.successful)
        assertEquals("LC_ROOT uid=0\n", output.stdout.toString(Charsets.UTF_8))
        assertTrue(output.stderr.contains("authorization returned"))
        assertTrue(output.diagnostic().contains("deadline_exceeded"))
    }

    @Test fun `missing su binary has no invented exit status`() {
        val output = RootShell.run("unused", 1, 1024, start = { throw IOException("error=2, No such file or directory") })
        assertNull(output.exitCode)
        assertFalse(output.successful)
        assertTrue(output.diagnostic().contains("No such file or directory"))
    }

    @Test fun `stdout overflow cannot be mistaken for a complete screenshot`() {
        val output = run("head -c 65536 /dev/zero", limit = 100)
        assertEquals(0, output.exitCode)
        assertEquals(100, output.stdout.size)
        assertTrue(output.stdoutOverflow)
        assertFalse(output.successful)
    }

    @Test fun `reflection failures expose actual cause while redacting credentials`() {
        val primary = IOException("connect failed EACCES token=private-value")
        primary.addSuppressed(IllegalStateException("release denied EPERM"))
        val message = RootDiagnostics.describe(InvocationTargetException(primary))
        assertTrue(message.contains("IOException"))
        assertTrue(message.contains("EACCES"))
        assertFalse(message.contains("InvocationTargetException"))
        assertFalse(message.contains("private-value"))
        assertTrue(message.contains("suppressed: IllegalStateException: release denied EPERM"))
    }

    @Test fun `a long wrapper and nested message keep the actual cause and final text`() {
        val original = IOException("EACCES " + "stack detail ".repeat(1500) + "final frame")
        val wrapper = IllegalStateException("stage entry " + "outer ".repeat(500), original)
        val card = RootDiagnostics.shorten(RootDiagnostics.describe(InvocationTargetException(wrapper)), 340)
        assertTrue(card, "IllegalStateException: stage entry" in card)
        assertTrue(card, "IOException: EACCES" in card && card.endsWith("final frame"))
        assertTrue(card.length <= 340)
    }

    @Test fun `authorization schemes and quoted values are redacted without swallowing the next line`() {
        val text = "Authorization: Bearer sample-private-auth\r\n" +
            "cookie: sample-private-cookie\npassword='sample-private password'\n" +
            "{\"raw_payload\":\"sample-private order\"}\nCaused by: java.io.IOException: EACCES"
        val safe = RootDiagnostics.sanitize(text)
        assertFalse("sample-private" in safe)
        assertTrue(safe.endsWith("Caused by: java.io.IOException: EACCES"))
    }
}
