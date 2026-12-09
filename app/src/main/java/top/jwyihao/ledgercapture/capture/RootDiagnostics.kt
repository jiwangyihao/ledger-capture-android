package top.jwyihao.ledgercapture.capture

import java.io.OutputStream
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException

/** Only bootstrap metadata belongs here: never pass UI nodes, pairing material or environment. */
internal object RootDiagnostics {
    const val LIMIT = 8192
    private val secrets = Regex("(?i)((?:token|secret|password|authorization|pairing|order(?:id|number)?|contentHash)[\\s\"']*[:=][\\s\"']*)[^\\s,;]+")
    private val longToken = Regex("[A-Za-z0-9_+/=-]{80,}")
    private val controls = Regex("[\\p{Cntrl}&&[^\\n\\t]]")

    fun sanitize(text: String): String = longToken.replace(
        secrets.replace(controls.replace(text.take(LIMIT), "?")) { "${it.groupValues[1]}[redacted]" },
        "[redacted-long-token]",
    )

    fun describe(error: Throwable): String {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val parts = ArrayList<String>(4)
        val pending = java.util.ArrayDeque<Pair<Throwable, Boolean>>()
        pending.add(error to false)
        while (pending.isNotEmpty() && seen.size < 8) {
            val (cause, suppressed) = pending.removeFirst()
            if (!seen.add(cause)) continue
            if (cause !is InvocationTargetException) {
                val errno = runCatching { cause.javaClass.getField("errno").getInt(cause) }.getOrNull()
                parts.add(buildString {
                    if (suppressed) append("suppressed: ")
                    append(cause.javaClass.simpleName)
                    if (errno != null) append(" errno=$errno")
                    cause.message?.let { append(": ").append(sanitize(it).take(600)) }
                })
            }
            val additional = cause.suppressed
            for (index in 0 until minOf(additional.size, 2)) pending.addLast(additional[index] to true)
            val next = if (cause is InvocationTargetException) cause.targetException else cause.cause
            if (next != null) pending.addFirst(next to suppressed)
        }
        return sanitize(parts.joinToString(" <- "))
    }

    fun stage(name: String) {
        System.err.println("LC_ROOT ${sanitize(name).replace('\n', ' ').take(700)}")
    }

    /** Bound each sanitized line; the supervisor retains bounded prefix/tail for the whole lifetime. */
    fun installStderr() {
        val original = System.err
        System.setErr(PrintStream(object : OutputStream() {
            private val line = java.io.ByteArrayOutputStream(256)
            @Synchronized override fun write(value: Int) {
                if (value == 10 || line.size() >= 1024) flushLine()
                if (value != 10) line.write(value)
            }
            @Synchronized override fun flush() { flushLine() }
            private fun flushLine() {
                if (line.size() == 0) return
                val safe = sanitize(line.toString("UTF-8"))
                line.reset()
                val bytes = (safe + "\n").toByteArray(Charsets.UTF_8)
                original.write(bytes)
                original.flush()
            }
        }, true, "UTF-8"))
    }
}
