package top.jwyihao.ledgercapture.capture

import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException

/** Only bootstrap metadata belongs here: never pass UI nodes, pairing material or environment. */
internal object RootDiagnostics {
    const val LIMIT = 8192
    // Shared ERE subset: scrub whole sensitive fields BEFORE splitting a stream into byte windows.
    private const val SENSITIVE = "(authorization|cookie|token|secret(_b64u|_hex)?|password|passwd|pairing|" +
        "api[_-]?key|private[_-]?key|order([_-]?(id|number))?|content[_-]?hash|raw[_-]?payload|" +
        "device[_-]?id|phone|account)[ \t\"']*[:=]|(bearer|basic)[ \t]+|https?://"
    private val secrets = Regex("($SENSITIVE).*", RegexOption.IGNORE_CASE)
    private val longToken = Regex("[A-Za-z0-9_+/=-]{80,}")
    private val controls = Regex("[\\p{Cntrl}&&[^\\n\\t]]")

    // Avoid non-portable sed /I flags on vendor shells. Do not store unsanitized native output.
    val streamFilter: String by lazy {
        val fields = Regex("[a-z]").replace(SENSITIVE) { "[${it.value}${it.value.uppercase()}]" }
        // Compress intermediate Java frames before byte sampling. Otherwise a long stack
        // on each side of a Caused by line can push it outside both retained windows.
        "s#($fields).*#[redacted]#; s#${longToken.pattern}#[redacted-long-token]#g\n" +
            "/^[[:space:]]+at [^ ]+\\(/ { ${'$'}!d; }"
    }

    fun sanitize(text: String): String {
        val safe = secrets.replace(controls.replace(text, "?"), "[redacted]")
        return shorten(longToken.replace(safe, "[redacted-long-token]"), LIMIT)
    }

    /** A budget is per field, not a cut across the concatenated report. Keep a nested cause too. */
    fun shorten(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val cause = maxOf(text.lastIndexOf("Caused by:", ignoreCase = true), text.lastIndexOf(" <- "))
        val side = (limit - 6) / 3
        if (cause in side until text.length - side) {
            val end = minOf(cause + side, text.length - side)
            return text.take(side) + " … " + text.substring(cause, end) + " … " + text.takeLast(side)
        }
        val head = (limit - 3) / 2
        return text.take(head) + " … " + text.takeLast(limit - 3 - head)
    }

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
                    cause.message?.let { append(": ").append(shorten(sanitize(it), 600)) }
                    if (!suppressed && cause.cause == null) {
                        // A broad startup stage alone cannot identify an indirect framework call.
                        cause.stackTrace.asSequence().filter { frame ->
                            frame.className.startsWith("android.") || frame.className.startsWith("com.android.")
                        }.take(3).forEach { frame ->
                            append(" @").append(frame.className.substringAfterLast('.')).append('.').append(frame.methodName)
                            if (frame.lineNumber > 0) append(':').append(frame.lineNumber)
                        }
                    }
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

    /** Some framework bootstraps replace System.err. Write our sanitized diagnostics to fd 2. */
    fun installStderr() {
        System.setErr(PrintStream(FileOutputStream(FileDescriptor.err), true, "UTF-8"))
    }
}
