package dev.omalauncher.linux

import android.system.Os
import android.system.OsConstants
import java.io.File

/** Linux guest sessions start with tawcroot `-s`, so the top process pid is also the session id of everything it leaves behind. */
fun killTree(process: Process) {
    val root = pidOf(process)
    if (root != null) {
        killSession(root)
        if (process.isAlive) runCatching { Os.kill(root, OsConstants.SIGKILL) }
    }
    process.destroy()
}

/** Linux sessions: SIGKILLs every process of session [sid]; repeated because a shell may fork a new child between reading /proc and the kill. */
internal fun killSession(sid: Int) {
    repeat(3) {
        val members = sessionMembers(sid)
        if (members.isEmpty()) return
        for (pid in members) runCatching { Os.kill(pid, OsConstants.SIGKILL) }
    }
}

private fun sessionMembers(sid: Int): List<Int> {
    val out = ArrayList<Int>()
    for (dir in File("/proc").listFiles().orEmpty()) {
        val pid = dir.name.toIntOrNull() ?: continue
        if (pid != sid && sessionOf(statFields(dir)) == sid) out.add(pid)
    }
    return out
}

/** tawcroot re-execs libtawcroot.so for every guest process, so Linux processes are the ones whose executable is it. */
internal fun guestProcess(
    exe: String?,
    tawcroot: String,
): Boolean = exe != null && (exe == tawcroot || exe.endsWith("/libtawcroot.so"))

internal fun sessionOf(fields: List<String>?): Int? = fields?.getOrNull(3)?.toIntOrNull()

/** Android's Process names its pid only in its text, "Process[pid=1234, hasExited=false]". */
internal fun pidOf(process: Process): Int? = Regex("""pid=(\d+)""").find(process.toString())?.groupValues?.get(1)?.toIntOrNull()

/** Linux /proc/<pid>/stat fields after the process name, from state on: ppid is [1], session is [3], utime/stime are [11]/[12]; null if unreadable. */
internal fun statFields(proc: File): List<String>? =
    runCatching { File(proc, "stat").readText() }.getOrNull()?.substringAfterLast(')')?.trim()?.split(' ')
