package dev.homedroid

import java.io.File

/**
 * How much memory each supervised service really uses now, from /proc. Free of Android so it can
 * be tested.
 *
 * A service is a tree, not one process: proot, the program it runs, and that program's workers.
 * Some of them (PostgreSQL's backends) start their own session, so the process group alone misses
 * them; a process counts for a service when it, or any ancestor, is in the service's group.
 */
object ModuleMemoryCore {
    class Proc(val pid: Int, val ppid: Int, val group: Int, val session: Int, val kb: () -> Long?)

    /** Parent, process group and session from `/proc/<pid>/stat`; the name in it may hold spaces and brackets. */
    fun parseStat(pid: Int, stat: String, kb: () -> Long?): Proc? {
        val f = stat.substringAfterLast(") ", "").split(' ')
        if (f.size < 4) return null
        return Proc(pid, f[1].toIntOrNull() ?: return null, f[2].toIntOrNull() ?: return null, f[3].toIntOrNull() ?: return null, kb)
    }

    /** The proportional share (Pss) in `smaps_rollup`, in kB: memory several processes share is counted once between them. */
    fun parsePss(rollup: String): Long? = rollup.lineSequence().firstOrNull { it.startsWith("Pss:") }
        ?.removePrefix("Pss:")?.trim()?.substringBefore(' ')?.toLongOrNull()

    /** Resident minus shared pages from `statm`, in kB: for kernels without `smaps_rollup`. Leaves shared memory out rather than counting it many times. */
    fun parsePrivate(statm: String, pageKb: Long): Long? {
        val f = statm.trim().split(' ')
        val resident = f.getOrNull(1)?.toLongOrNull() ?: return null
        val shared = f.getOrNull(2)?.toLongOrNull() ?: return null
        return (resident - shared).coerceAtLeast(0) * pageKb
    }

    /** Memory in kB of each service in [roots] (name to process group). A service with no readable process is left out. */
    fun attribute(procs: List<Proc>, roots: Map<String, Int>): Map<String, Long> {
        val byGroup = roots.entries.filter { it.value > 0 }.associate { it.value to it.key }
        if (byGroup.isEmpty()) return emptyMap()
        val byPid = procs.associateBy { it.pid }
        val out = HashMap<String, Long>()
        for (p in procs) {
            val owner = owner(p, byPid, byGroup) ?: continue
            // Read only for processes that count: a rollup makes the kernel walk the process's whole memory map.
            val kb = p.kb() ?: continue
            out[owner] = (out[owner] ?: 0L) + kb
        }
        return out
    }

    private fun owner(start: Proc, byPid: Map<Int, Proc>, byGroup: Map<Int, String>): String? {
        var p: Proc? = start
        // Bounded: the list is not one instant's picture, so parents could even form a loop.
        repeat(MAX_DEPTH) {
            val at = p ?: return null
            (byGroup[at.group] ?: byGroup[at.session])?.let { return it }
            p = byPid[at.ppid]
        }
        return null
    }

    fun readProcs(pageKb: Long, proc: File = File("/proc")): List<Proc> = proc.list().orEmpty().mapNotNull { name ->
        val pid = name.toIntOrNull() ?: return@mapNotNull null
        val dir = File(proc, name)
        val stat = read(File(dir, "stat")) ?: return@mapNotNull null
        parseStat(pid, stat) {
            read(File(dir, "smaps_rollup"))?.let(::parsePss) ?: read(File(dir, "statm"))?.let { parsePrivate(it, pageKb) }
        }
    }

    private fun read(f: File): String? = try { f.readText() } catch (_: java.io.IOException) { null }

    private const val MAX_DEPTH = 32
}
