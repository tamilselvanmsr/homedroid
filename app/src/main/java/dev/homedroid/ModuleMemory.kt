package dev.homedroid

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants

/**
 * The memory figure on module cards. Status polls get the last figures at once; a new measurement
 * runs on its own thread, at most every [EVERY_MS] and only while someone is looking.
 */
object ModuleMemory {
    private const val EVERY_MS = 30_000L
    private val pageKb = (Os.sysconf(OsConstants._SC_PAGESIZE).takeIf { it > 0 } ?: 4096L) / 1024

    @Volatile private var last: Map<String, Long> = emptyMap()
    private var startedAt = 0L
    private var measuring = false

    /** kB per running service; empty until the first measurement is in. */
    fun current(daemons: List<Supervisor.Daemon>): Map<String, Long> {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (measuring || startedAt != 0L && now - startedAt < EVERY_MS) return last
            measuring = true
            startedAt = now
        }
        val roots = daemons.associate { it.spec.name to it.group }
        Thread({
            try {
                last = ModuleMemoryCore.attribute(ModuleMemoryCore.readProcs(pageKb), roots)
            } catch (_: Exception) {
            } finally {
                synchronized(this) { measuring = false }
            }
        }, "module-memory").apply { isDaemon = true; start() }
        return last
    }
}
