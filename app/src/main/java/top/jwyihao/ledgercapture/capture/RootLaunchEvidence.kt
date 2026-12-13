package top.jwyihao.ledgercapture.capture

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** A single attempt. Never search other directories to fill in missing evidence. */
internal class RootLaunchEvidence(private val directory: File) {
    private val unavailable = mutableListOf<String>()

    fun render(expanded: Boolean): String {
        val status = read("status", 768)
        val result = read("result", RootDiagnostics.LIMIT)
        val shellExit = result.substringBefore(' ').substringBefore('\n').takeIf { it.startsWith("su/shell_exit=") }
        val shellMessage = result.removePrefix(shellExit.orEmpty()).lineSequence()
            .filterNot { it.startsWith("LC_ROOT uid=") || it.startsWith("LC_ROOT context=") ||
                it.startsWith("LC_ROOT CapEff=") || it.startsWith("LC_ROOT detached_pid=") }
            .joinToString("\n").trim()
        val daemonExit = status.number("daemon_exit") ?: read("daemon-exit", 16).toIntOrNull()
        val supervisorExit = status.number("supervisor_exit")
        val err = stream("stderr", expanded, 3600, 360)
        val out = stream("stdout", expanded, 1600, if (err.isEmpty()) 360 else 160)
        return buildString {
            daemonExit?.let { append("daemon_exit=$it  ") }
            supervisorExit?.let { append("supervisor_exit=$it  ") }
            append(shellExit ?: "su/shell_exit=unavailable")
            when {
                err.isNotEmpty() -> append("\ndaemon stderr: $err")
                out.isNotEmpty() -> append("\ndaemon stderr：未捕获输出")
                daemonExit != null || supervisorExit != null -> append("\ndaemon stderr/stdout：未捕获输出")
                else -> append("\ndaemon stderr/stdout：暂无输出，未记录退出码")
            }
            if (out.isNotEmpty()) append("\ndaemon stdout: $out")
            if (shellMessage.isNotEmpty()) {
                append("\nsu/shell: ").append(RootDiagnostics.shorten(shellMessage, if (expanded) 1100 else 200))
            }
            if (unavailable.isNotEmpty()) append("\n诊断文件读取失败：").append(unavailable.joinToString())
            if (expanded) {
                status.number("daemon_pid")?.let { append("\ndaemon_pid=$it") }
                status.number("supervisor_pid")?.let { append("  supervisor_pid=$it") }
                result.lineSequence().filter { it.startsWith("LC_ROOT context=") || it.startsWith("LC_ROOT CapEff=") }
                    .forEach { append('\n').append(it.take(128)) }
                append("\nattempt=").append(directory.name)
            }
        }
    }

    private fun String.number(key: String): Int? = lineSequence().firstOrNull { it.startsWith("$key=") }
        ?.substringAfter('=')?.trim()?.toIntOrNull()

    private fun stream(name: String, expanded: Boolean, fullLimit: Int, cardLimit: Int): String {
        val head = read(name, RootDiagnostics.LIMIT)
        val tail = read("$name-tail", 4096, fromEnd = true)
        val text = when {
            tail.isEmpty() -> head
            head.isEmpty() -> tail
            else -> "$head\n…\n$tail"
        }
        if (expanded && text.length <= fullLimit) return text
        // Startup stages and identity lines can occupy several screens before the first error.
        val start = failureLine.find(text)?.range?.first ?: 0
        val error = text.substring(start)
        if (!expanded) return RootDiagnostics.shorten(error, cardLimit)
        val prelude = RootDiagnostics.shorten(text.substring(0, start), fullLimit / 4)
        return prelude + RootDiagnostics.shorten(error, fullLimit - prelude.length)
    }

    private fun read(name: String, budget: Int, fromEnd: Boolean = false): String {
        return try {
            RandomAccessFile(File(directory, name), "r").use { input ->
                val length = input.length()
                if (length == 0L) return ""
                val count = minOf(length, budget.toLong()).toInt()
                if (fromEnd) input.seek(length - count)
                val bytes = ByteArray(count)
                input.readFully(bytes)
                RootDiagnostics.sanitize(bytes.toString(Charsets.UTF_8)).trim()
            }
        } catch (error: IOException) {
            unavailable.add("$name (${error.javaClass.simpleName})")
            ""
        }
    }

    private companion object {
        val failureLine = Regex("(?im)^.*?(?:bootstrap[-_]failed|uncaught|terminating:|fatal|exception|error:|failed |caused by:|avc:|denied|not found)")
    }
}
