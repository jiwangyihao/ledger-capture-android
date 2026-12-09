package top.jwyihao.ledgercapture.capture

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** One deadline includes authorization, execution and pipe draining. Never discard partial evidence. */
internal object RootShell {
    data class Output(
        val stdout: ByteArray,
        val stderr: String,
        val exitCode: Int?,
        val timedOut: Boolean = false,
        val stdoutOverflow: Boolean = false,
        val startError: String? = null,
    ) {
        val successful: Boolean get() = exitCode == 0 && !timedOut && !stdoutOverflow && startError == null
        fun diagnostic(): String = buildString {
            append("su/shell_exit=${exitCode ?: "unavailable"}")
            if (timedOut) append(" deadline_exceeded")
            if (stdoutOverflow) append(" stdout_limit_exceeded")
            startError?.let { append(" start_error=$it") }
            if (stderr.isNotBlank()) append(" stderr=${RootDiagnostics.sanitize(stderr)}")
        }
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    // Adapter is supplied per call, never a mutable global or a production su fallback.
    fun run(
        command: String,
        timeoutSeconds: Long,
        maxOutputBytes: Int,
        detachedLaunch: Boolean = false,
        start: (List<String>) -> Process = { ProcessBuilder(it).start() },
    ): Output {
        require(timeoutSeconds > 0 && maxOutputBytes > 0)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        val expires = System.currentTimeMillis() / 1000 + timeoutSeconds
        // The launcher has its own pre-detach deadline. A process-group timeout around it would
        // kill the supposedly detached companion on some su implementations.
        val bounded = if (detachedLaunch) command else """
            command -v date >/dev/null 2>&1 || { echo 'date: not found' >&2; exit 127; }
            command -v timeout >/dev/null 2>&1 || { echo 'timeout: not found' >&2; exit 127; }
            remaining=${'$'}(( $expires - ${'$'}(date +%s) ))
            [ "${'$'}remaining" -gt 0 ] || exit 124
            exec timeout -k 1 "${'$'}{remaining}s" sh -c ${quote(command)}
        """.trimIndent()
        val process = try { start(listOf("su", "-c", bounded)) } catch (error: Exception) {
            return Output(ByteArray(0), "", null, startError = RootDiagnostics.describe(error))
        }
        val stdout = Pipe(process.inputStream, maxOutputBytes)
        val stderr = Pipe(process.errorStream, 8192)
        fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
        var timedOut = false
        try {
            if (!process.waitFor(remaining(), TimeUnit.NANOSECONDS)) {
                timedOut = true
                process.destroyForcibly()
            }
            stdout.thread.join(TimeUnit.NANOSECONDS.toMillis(remaining()).coerceAtLeast(1))
            stderr.thread.join(TimeUnit.NANOSECONDS.toMillis(remaining()).coerceAtLeast(1))
            if (stdout.thread.isAlive || stderr.thread.isAlive) timedOut = true
            return Output(
                stdout.snapshot(), RootDiagnostics.sanitize(stderr.snapshot().toString(Charsets.UTF_8)),
                if (process.isAlive) null else process.exitValue(), timedOut, stdout.overflow,
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    private class Pipe(stream: InputStream, private val limit: Int) {
        private val retained = ByteArrayOutputStream(minOf(limit, 8192))
        @Volatile var overflow = false
            private set
        val thread = Thread({
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    synchronized(retained) {
                        val size = minOf(count, limit - retained.size())
                        if (size < count) overflow = true
                        if (size > 0) retained.write(buffer, 0, size)
                    }
                    // Drain even after the retention limit: stderr floods must not deadlock su.
                }
            } catch (_: java.io.IOException) {
                // Closing a deadline-expired process is expected; retain bytes read so far.
            }
        }, "ledger-root-pipe").apply { isDaemon = true; start() }
        fun snapshot(): ByteArray = synchronized(retained) { retained.toByteArray() }
    }

    fun checked(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ByteArray {
        val output = run(command, timeoutSeconds, maxOutputBytes)
        check(output.successful) { output.diagnostic() }
        return output.stdout
    }
}
