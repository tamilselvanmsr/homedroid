package dev.homedroid

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModuleMemoryCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun proc(pid: Int, ppid: Int, group: Int, session: Int = group, kb: Long? = 100) = ModuleMemoryCore.Proc(pid, ppid, group, session) { kb }

    @Test fun parsesStatWithAwkwardNames() {
        val p = ModuleMemoryCore.parseStat(42, "42 (node (a) b) S 7 40 39 0 -1 4194304", { 1 })!!
        assertEquals(7, p.ppid); assertEquals(40, p.group); assertEquals(39, p.session)
        assertNull(ModuleMemoryCore.parseStat(42, "", { 1 }))
        assertNull(ModuleMemoryCore.parseStat(42, "42 (x) S 7", { 1 }))
    }

    @Test fun parsesMemory() {
        assertEquals(1234L, ModuleMemoryCore.parsePss("5590-7ffc ---p 0 [rollup]\nRss:    5000 kB\nPss:                1234 kB\nPss_Anon: 1 kB\n"))
        assertNull(ModuleMemoryCore.parsePss("Rss: 1 kB\nPss_Anon: 1 kB\n"))
        assertEquals((300L - 100) * 4, ModuleMemoryCore.parsePrivate("9000 300 100 1 0 50 0\n", 4))
        assertEquals(0L, ModuleMemoryCore.parsePrivate("9000 100 300", 4))
        assertNull(ModuleMemoryCore.parsePrivate("", 4))
    }

    @Test fun workersInTheirOwnSessionStillCount() {
        val procs = listOf(
            proc(1, 0, 1, kb = 9999), // init
            proc(10, 5, 10), proc(11, 10, 10), // proot and postgres
            proc(12, 11, 12), proc(13, 12, 13), // a backend that called setsid, and its child
            proc(20, 5, 20, kb = 7), // another service
            proc(30, 5, 30, kb = 5), // nobody's
        )
        assertEquals(mapOf("pg" to 400L, "web" to 7L), ModuleMemoryCore.attribute(procs, mapOf("pg" to 10, "web" to 20, "off" to 0)))
    }

    @Test fun unreadableProcessesAndLoopsAreHarmless() {
        val procs = listOf(proc(10, 5, 10, kb = null), proc(40, 41, 40), proc(41, 40, 41))
        assertTrue(ModuleMemoryCore.attribute(procs, mapOf("a" to 10)).isEmpty())
        assertTrue(ModuleMemoryCore.attribute(procs, emptyMap()).isEmpty())
    }

    @Test fun onlyReadsMemoryOfProcessesThatCount() {
        val other = ModuleMemoryCore.Proc(9, 1, 9, 9) { throw AssertionError("not ours") }
        assertEquals(mapOf("a" to 100L), ModuleMemoryCore.attribute(listOf(other, proc(10, 5, 10)), mapOf("a" to 10)))
    }

    @Test fun readsAProcFolder() {
        fun put(pid: Int, name: String, text: String) = File(tmp.root, "$pid").apply { mkdirs() }.let { File(it, name).writeText(text) }
        put(10, "stat", "10 (a) S 5 10 10"); put(10, "smaps_rollup", "Pss: 70 kB\n")
        put(11, "stat", "11 (b) S 10 10 10"); put(11, "statm", "9 6 1 0 0 0 0") // no rollup: falls back
        File(tmp.root, "12").mkdirs() // gone while reading
        File(tmp.root, "uptime").writeText("1")
        assertEquals(mapOf("a" to 90L), ModuleMemoryCore.attribute(ModuleMemoryCore.readProcs(4, tmp.root), mapOf("a" to 10)))
    }
}
