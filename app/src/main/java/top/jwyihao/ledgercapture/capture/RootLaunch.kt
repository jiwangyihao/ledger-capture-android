package top.jwyihao.ledgercapture.capture

import java.io.File
import java.util.UUID

/** Each attempt owns precreated, app-owned private inodes; root never creates diagnostic files. */
internal class RootLaunch private constructor(
    val directory: File,
    val identity: String,
    val attempt: String,
) {
    val key: String get() = "$REVISION:$identity"
    private val status = File(directory, "status")
    private val daemonExit = File(directory, "daemon-exit")
    private val stderr = File(directory, "stderr")
    private val stderrTail = File(directory, "stderr-tail")
    private val result = File(directory, "result")

    fun command(uid: Int, apk: String, deadlineSeconds: Long, tools: Tools = Tools()): String {
        val q = RootShell::quote
        val redactor = """sed -E 's/(([Tt][Oo][Kk][Ee][Nn]|[Ss][Ee][Cc][Rr][Ee][Tt]|[Pp][Aa][Ss][Ss][Ww][Oo][Rr][Dd]|[Aa][Uu][Tt][Hh][Oo][Rr][Ii][Zz][Aa][Tt][Ii][Oo][Nn]|[Pp][Aa][Ii][Rr][Ii][Nn][Gg]|orderId|contentHash)[=: ]+)[^ ,;]+/\1[redacted]/g; s/[A-Za-z0-9_+=\/-]{80,}/[redacted-long-token]/g'"""
        val exitTrap = """rc=${'$'}?; printf 'supervisor_exit=%s\n' "${'$'}rc" >> ${q(status.path)}"""
        val supervisor = """
            trap '' HUP
            trap ${q(exitTrap)} EXIT
            printf 'supervisor_pid=%s\n' "${'$'}${'$'}" >> ${q(status.path)}
            (
                CLASSPATH=${q(apk)} ${q(tools.appProcess)} ${q(tools.processDirectory)} --nice-name=ledger-capture-root ${q("top.jwyihao.ledgercapture.capture.RootCaptureDaemon")} ${q(uid.toString())} ${q(apk)} >/dev/null &
                child=${'$'}!
                printf 'daemon_pid=%s\n' "${'$'}child" >> ${q(status.path)}
                wait "${'$'}child"
                rc=${'$'}?
                printf '%s\n' "${'$'}rc" > ${q(daemonExit.path)}
                printf 'daemon_exit=%s\n' "${'$'}rc" >> ${q(status.path)}
                exit "${'$'}rc"
            ) 2>&1 | {
                # Retain only a bounded bootstrap prefix, then keep draining to avoid SIGPIPE.
                # No order/pairing arguments or environment dumps are part of this invocation.
                head -c ${RootDiagnostics.LIMIT} | $redactor | head -c ${RootDiagnostics.LIMIT} > ${q(stderr.path)}
                tail -c 4096 | $redactor | head -c 4096 > ${q(stderrTail.path)}
            }
            [ -s ${q(daemonExit.path)} ] || exit 125
            read -r rc < ${q(daemonExit.path)}
            exit "${'$'}rc"
        """.trimIndent()
        return """
            umask 077
            for tool in id date setsid sh head tail sed sleep; do
                command -v "${'$'}tool" >/dev/null 2>&1 || { printf '%s: not found\n' "${'$'}tool" >&2; exit 127; }
            done
            observed_uid=${'$'}(id -u) || exit 77
            printf 'LC_ROOT uid=%s attempt=%s\n' "${'$'}observed_uid" ${q(attempt)}
            [ "${'$'}observed_uid" = 0 ] || exit 77
            [ "${'$'}(date +%s)" -le $deadlineSeconds ] || { echo 'LC_ROOT authorization_deadline_exceeded' >&2; exit 124; }
            [ -x ${q(tools.appProcess)} ] || { echo 'app_process: missing or not executable' >&2; exit 126; }
            # Report selected profile, never change UID, namespace, capabilities or SELinux.
            if [ -r /proc/self/attr/current ]; then
                IFS= read -r domain < /proc/self/attr/current
                printf 'LC_ROOT context=%s\n' "${'$'}domain"
            fi
            if [ -r /proc/self/status ]; then
                while read -r name value rest; do
                    case "${'$'}name" in CapEff:) printf 'LC_ROOT CapEff=%s\n' "${'$'}value";; esac
                done < /proc/self/status
            fi
            trap '' HUP
            setsid sh -c ${q(supervisor)} </dev/null >/dev/null 2>>${q(stderr.path)} &
            detached=${'$'}!
            printf 'LC_ROOT detached_pid=%s\n' "${'$'}detached"
            n=0
            while [ "${'$'}n" -lt 20 ]; do
                if [ -s ${q(daemonExit.path)} ]; then
                    read -r rc < ${q(daemonExit.path)}
                    exit "${'$'}rc"
                fi
                if [ -s ${q(status.path)} ]; then exit 0; fi
                sleep 0.1
                n=${'$'}((n + 1))
            done
            echo 'LC_ROOT supervisor_did_not_start' >&2
            exit 125
        """.trimIndent()
    }

    fun record(output: RootShell.Output) {
        val summary = output.diagnostic().substringBefore(" stderr=")
        result.writeText(RootDiagnostics.sanitize("attempt=$attempt\napk_identity=$identity\n$summary\n" +
            output.stdout.toString(Charsets.UTF_8) + "\nstderr=" + output.stderr))
    }

    fun evidence(): String = RootDiagnostics.sanitize(buildString {
        append("attempt=$attempt apk_identity=$identity\n")
        for ((file, budget) in listOf(status to 768, result to 1536, stderr to 2048, stderrTail to 2048)) {
            if (file.exists()) append(file.name).append(": ").append(file.inputStream().use { input ->
                val bytes = ByteArray(budget)
                var count = 0
                while (count < bytes.size) {
                    val size = input.read(bytes, count, bytes.size - count)
                    if (size < 0) break
                    count += size
                }
                String(bytes, 0, count, Charsets.UTF_8)
            }).append('\n')
        }
    })

    fun hasExited(): Boolean = daemonExit.length() > 0
    fun rootObserved(output: RootShell.Output): Boolean = output.stdout.toString(Charsets.UTF_8)
        .lineSequence().any { it == "LC_ROOT uid=0 attempt=$attempt" }

    data class Tools(val appProcess: String = "/system/bin/app_process", val processDirectory: String = "/system/bin")

    companion object {
        const val REVISION = "supervised-v031-1"
        fun attemptKey(identity: String) = "$REVISION:$identity"
        fun shouldAttempt(previous: String?, identity: String): Boolean = previous != attemptKey(identity)
        fun create(root: File, identity: String): RootLaunch {
            if (!root.exists()) check(root.mkdirs()) { "Cannot create private root diagnostics" }
            privatePermissions(root, true)
            // Keep bounded history. Active processes only hold already-open descriptors in old attempts.
            root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }
                ?.drop(2)?.forEach { it.deleteRecursively() }
            val attempt = UUID.randomUUID().toString()
            val directory = File(root, attempt)
            check(directory.mkdir()) { "Cannot create root attempt" }
            privatePermissions(directory, true)
            for (name in listOf("status", "daemon-exit", "stderr", "stderr-tail", "result")) {
                val file = File(directory, name)
                check(file.createNewFile()) { "Cannot precreate root diagnostic" }
                privatePermissions(file, false)
            }
            return RootLaunch(directory, identity, attempt)
        }
        fun open(root: File, attempt: String, identity: String): RootLaunch? {
            if (!Regex("[a-f0-9-]{36}").matches(attempt)) return null
            val directory = File(root, attempt)
            return if (directory.isDirectory) RootLaunch(directory, identity, attempt) else null
        }
        private fun privatePermissions(file: File, directory: Boolean) {
            check(file.setReadable(false, false) && file.setWritable(false, false) && file.setExecutable(false, false) &&
                file.setReadable(true, true) && file.setWritable(true, true) && (!directory || file.setExecutable(true, true))) {
                "Cannot restrict root diagnostic permissions"
            }
        }
    }
}
