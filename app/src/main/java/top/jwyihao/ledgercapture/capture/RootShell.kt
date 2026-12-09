package top.jwyihao.ledgercapture.capture

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Bounded pipes and a wall-clock deadline, including time spent in the root authorization UI. */
internal object RootShell {
    data class Output(val stdout: ByteArray, val stderr: String, val exitCode: Int)

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun run(command: String, timeoutSeconds: Long, maxOutputBytes: Int): Output {
        // Authorization time belongs to the same deadline as execution, not a second timeout.
        // The root-side process-group timeout can kill descendants the app UID cannot kill.
        val expiresAtSeconds = (System.currentTimeMillis() + timeoutSeconds * 1000) / 1000
        val bounded = "remaining=\$(( $expiresAtSeconds - \$(date +%s) )); " +
            "[ \"\$remaining\" -gt 0 ] || exit 124; " +
            "exec /system/bin/timeout -k 1 \"\${remaining}s\" /system/bin/sh -c ${quote(command)}"
        val process = ProcessBuilder("su", "-c", bounded).start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        fun drain(stream: InputStream, limit: Int, rejectOverflow: Boolean): FutureTask<ByteArray> {
            val task = FutureTask {
                val bytes = ByteArrayOutputStream(minOf(limit, 8192))
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    if (rejectOverflow && count > limit - bytes.size()) {
                        process.destroyForcibly()
                        error("Root command output exceeds $limit bytes")
                    }
                    val retained = minOf(count, limit - bytes.size())
                    if (retained > 0) bytes.write(buffer, 0, retained)
                    // Always consume stderr, even after retaining its bounded diagnostic prefix.
                }
                bytes.toByteArray()
            }
            Thread(task, "ledger-root-pipe").apply { isDaemon = true; start() }
            return task
        }
        val stdout = drain(process.inputStream, maxOutputBytes, true)
        val stderr = drain(process.errorStream, 8192, false)
        try {
            check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "Root authorization or command timed out" }
            fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(1)
            return Output(
                stdout.get(remaining(), TimeUnit.NANOSECONDS),
                stderr.get(remaining(), TimeUnit.NANOSECONDS).toString(Charsets.UTF_8),
                process.exitValue(),
            )
        } finally {
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            stdout.cancel(true)
            stderr.cancel(true)
        }
    }

    fun checked(command: String, timeoutSeconds: Long, maxOutputBytes: Int): ByteArray {
        val output = run(command, timeoutSeconds, maxOutputBytes)
        check(output.exitCode == 0) { "Root command failed (exit=${output.exitCode})" }
        return output.stdout
    }
}
