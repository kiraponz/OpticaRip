package com.kira3.imageripping.rip

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class CueSourcesTest {
    @Test
    fun ignoresSidecarsAndOtherImagesAndKeepsCueOrder() {
        val picked = listOf("b.bin", "a.sbi", "a.log", "extra.bin", "a.bin")
        assertEquals(listOf("a.bin", "b.bin"), cueSources(listOf("a.bin", "b.bin", "b.bin"), picked) { it })
    }

    @Test(expected = IOException::class)
    fun rejectsAmbiguousNames() {
        cueSources(listOf("a.bin"), listOf("one/a.bin", "two/a.bin")) { it.substringAfterLast('/') }
    }
}
