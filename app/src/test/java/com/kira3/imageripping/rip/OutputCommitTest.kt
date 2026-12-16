package com.kira3.imageripping.rip

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class OutputCommitTest {
    private val files = mutableMapOf("a" to "oldA", "b" to "oldB", "tmpA" to "newA", "tmpB" to "newB")

    private val leftovers = mutableListOf<String>()
    private fun commit(failAt: Int = -1, failRestore: Boolean = false, failCleanup: Boolean = false) {
        var calls = 0
        fun rename(from: String, to: String): String {
            if (++calls == failAt || (failRestore && calls == 5)) throw IOException("failed $from")
            check(to !in files)
            files[to] = files.remove(from)!!
            return to
        }
        commitWithBackups(
            listOf("a" to "a", "b" to "b"), ::rename,
            delete = { !failCleanup && files.remove(it) != null },
            onBackupLeft = { leftovers += it },
            discardNew = { files.entries.removeAll { it.value.startsWith("new") } },
        ) {
            rename("tmpA", "a")
            rename("tmpB", "b")
        }
    }

    @Test fun failureDuringBackupRestoresEarlierFiles() {
        assertThrows(IOException::class.java) { commit(2) }
        assertEquals(mapOf("a" to "oldA", "b" to "oldB"), files)
    }

    @Test fun failureAfterFirstReplacementRestoresBoth() {
        assertThrows(IOException::class.java) { commit(4) }
        assertEquals(mapOf("a" to "oldA", "b" to "oldB"), files)
    }

    @Test fun restoreFailureKeepsBackupAndRestoresOtherFiles() {
        assertThrows(IOException::class.java) { commit(4, failRestore = true) }
        assertEquals("oldA", files["a"])
        assertEquals("oldB", files.filterKeys { it.endsWith(".bak") }.values.single())
    }

    @Test fun cleanupFailureKeepsNewOutputAndReportsBackups() {
        commit(failCleanup = true)
        assertEquals("newA", files["a"])
        assertEquals("newB", files["b"])
        assertEquals(listOf("oldA", "oldB"), leftovers.map { files[it] })
    }

    @Test fun successRemovesBackups() {
        commit()
        assertEquals(mapOf("a" to "newA", "b" to "newB"), files)
    }
}
