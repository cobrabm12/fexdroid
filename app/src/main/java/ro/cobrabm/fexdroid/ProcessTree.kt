package ro.cobrabm.fexdroid

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

/**
 * Stops a started program together with everything it spawned. Process.destroy() only
 * signals the direct child (usually /bin/sh); FEX, Steam, steamwebhelper and the game
 * below it would keep running and hold CPU, RAM and the X display.
 * Everything here runs as the app's uid, so /proc of these processes is readable.
 */
object ProcessTree {
    private val pidRegex = Regex("pid=(\\d+)")

    /** PID of a process started with ProcessBuilder (Android's UNIXProcess), or -1. */
    fun pidOf(p: Process): Int {
        pidRegex.find(p.toString())?.let { return it.groupValues[1].toInt() }
        return runCatching {
            p.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(p)
        }.getOrDefault(-1)
    }

    // A proc stat record fits in one page. Reuse the buffer across all visible PIDs
    // instead of allocating a buffered reader and decoder for every short line.
    private fun stat(pid: Int, buffer: ByteArray): String? = try {
        val n = File("/proc/$pid/stat").inputStream().use { it.read(buffer) }
        if (n <= 0 || n == buffer.size) null else String(buffer, 0, n, Charsets.ISO_8859_1)
    } catch (_: IOException) {
        null // Unreadable process or one which exited during the scan.
    } catch (_: SecurityException) {
        null
    }

    /** pid -> ppid for every process we can see (other uids are hidden or unreadable). */
    private fun parents(): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        val buffer = ByteArray(4096)
        File("/proc").list()?.forEach { name ->
            val pid = name.toIntOrNull() ?: return@forEach
            val stat = stat(pid, buffer) ?: return@forEach
            parentPid(stat)?.let { out[pid] = it }
        }
        return out
    }

    /** Skip pid, (comm) and state without splitting all 52 fields for each process. */
    internal fun parentPid(stat: String): Int? {
        val end = stat.lastIndexOf(')')
        if (end < 0 || end + 4 >= stat.length || stat[end + 1] != ' ' || stat[end + 3] != ' ') return null
        val start = end + 4
        val next = stat.indexOf(' ', start)
        if (next < 0) return null
        return stat.substring(start, next).toIntOrNull()
    }

    /** Traverse one snapshot, even when several clients share a subtree. Never descend
     * from init or the app itself, which can own unrelated sessions. */
    internal fun targets(roots: List<Int>, snapshot: Map<Int, Int>, self: Int): List<Int> {
        val children = snapshot.entries.groupBy({ it.value }, { it.key })
        val seen = LinkedHashSet<Int>()
        val queue = ArrayDeque<Int>()
        for (root in roots) {
            queue.addLast(root)
            while (queue.isNotEmpty()) {
                val pid = queue.removeFirst()
                if (pid <= 1 || pid == self || !seen.add(pid)) continue
                children[pid]?.let { queue.addAll(it) }
            }
        }
        return seen.toList()
    }

    /** Still running (a zombie only waits to be reaped by its parent). */
    private fun alive(pid: Int, buffer: ByteArray): Boolean {
        val stat = stat(pid, buffer) ?: return false
        return !stat.substringAfterLast(')').trimStart().startsWith("Z")
    }

    /**
     * Processes already re-parented to init whose command line mentions [dir] (programs
     * from our rootfs whose parent exited earlier, e.g. daemonized Steam helpers),
     * except the ones whose command line contains one of [keep].
     */
    private fun orphansUnder(snapshot: Map<Int, Int>, dir: String, keep: List<String>): List<Int> =
        snapshot.filter { (pid, ppid) -> ppid == 1 && pid != Os.getpid() }.keys.filter { pid ->
            val cmd = runCatching { File("/proc/$pid/cmdline").readText().replace('\u0000', ' ') }.getOrDefault("")
            dir in cmd && keep.none { it in cmd }
        }

    private fun signal(pid: Int, sig: Int) {
        if (pid <= 1 || pid == Os.getpid()) return
        runCatching { Os.kill(pid, sig) }
    }

    /**
     * SIGTERM to every process in the trees of [roots], then SIGKILL to what is still
     * alive after [graceMs]. Blocks for at most [graceMs] plus a moment: call off the UI thread.
     */
    fun killTrees(
        roots: List<Process>, extra: List<Int> = emptyList(), graceMs: Long = 2000,
        orphanDir: String? = null, keep: List<String> = emptyList(), log: (String) -> Unit = {},
    ) {
        val snapshot = parents()
        val orphans = if (orphanDir == null) emptyList() else orphansUnder(snapshot, orphanDir, keep)
        // The session can retain exited Process objects whose PID has since been reused.
        val live = roots.filter { it.isAlive }
        val pids = targets(live.map(::pidOf) + extra + orphans, snapshot, Os.getpid())
        pids.forEach { signal(it, OsConstants.SIGTERM) }
        live.forEach { it.destroy() }
        val deadline = SystemClock.elapsedRealtime() + graceMs
        val buffer = ByteArray(4096)
        while (SystemClock.elapsedRealtime() < deadline && pids.any { alive(it, buffer) }) SystemClock.sleep(50)
        val left = pids.filter { alive(it, buffer) }
        if (left.isNotEmpty()) {
            log("Processes that did not stop in ${graceMs} ms are killed: ${left.joinToString()}")
            left.forEach { signal(it, OsConstants.SIGKILL) }
        }
        live.forEach { runCatching { it.destroyForcibly() } }
    }
}
