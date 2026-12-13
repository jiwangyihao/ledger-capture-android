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
    private val stdout = File(directory, "stdout")
    private val result = File(directory, "result")

    fun command(uid: Int, apk: String, deadlineSeconds: Long, tools: Tools = Tools()): String {
        val q = RootShell::quote
        val entry = RootCaptureDaemon::class.java.name
        val exitTrap = """rc=${'$'}?; printf 'supervisor_exit=%s\n' "${'$'}rc" >> ${q(status.path)}"""
        val supervisor = """
            trap '' HUP
            trap ${q(exitTrap)} EXIT
            printf 'supervisor_pid=%s\n' "${'$'}${'$'}" >> ${q(status.path)}
            collect() {
                sed -E ${q(RootDiagnostics.streamFilter)} | {
                    head -c ${RootDiagnostics.LIMIT} > "${'$'}1"
                    tail -c 4096 > "${'$'}1-tail"
                }
            }
            # fd 3 goes to the stdout reader. The inner pipe gets only child stderr,
            # including exec/linker failures before Kotlin main has run.
            {
                (
                    CLASSPATH=${q(apk)} ${q(tools.appProcess)} ${q(tools.processDirectory)} --nice-name=ledger-capture-root ${q(entry)} ${q(uid.toString())} ${q(apk)} >&3 3>&- &
                    child=${'$'}!
                    printf 'daemon_pid=%s\n' "${'$'}child" >> ${q(status.path)}
                    wait "${'$'}child"
                    printf '%s\n' "${'$'}?" > ${q(daemonExit.path)}
                ) 2>&1 | collect ${q(stderr.path)}
            } 3>&1 | collect ${q(stdout.path)}
            [ -s ${q(daemonExit.path)} ] || exit 125
            read -r rc < ${q(daemonExit.path)}
            printf 'daemon_exit=%s\n' "${'$'}rc" >> ${q(status.path)}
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
            ( : < ${q(apk)} ) || { echo 'base APK: cannot open CLASSPATH input' >&2; exit 66; }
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
        val shellOutput = output.stdout.toString(Charsets.UTF_8).replace(" attempt=$attempt", "")
        result.writeText(RootDiagnostics.sanitize(output.diagnostic() + "\n" + shellOutput))
    }

    fun evidence(expanded: Boolean = true): String = RootLaunchEvidence(directory).render(expanded)

    // A child exit alone races both pipe drains. The supervisor trap runs after both have closed.
    fun hasExited(): Boolean = status.isFile && status.useLines { lines ->
        lines.any { it.startsWith("supervisor_exit=") && it.substringAfter('=').toIntOrNull() != null }
    }
    fun rootObserved(output: RootShell.Output): Boolean = output.stdout.toString(Charsets.UTF_8)
        .lineSequence().any { it == "LC_ROOT uid=0 attempt=$attempt" }

    data class Tools(val appProcess: String = "/system/bin/app_process", val processDirectory: String = "/system/bin")

    companion object {
        const val REVISION = "supervised-v031-2"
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
            for (name in listOf("status", "daemon-exit", "stderr", "stderr-tail", "stdout", "stdout-tail", "result")) {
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
