package com.kira3.imageripping.rip

import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ChdReadbackTest {
    private val data = ByteArray((1 shl 20) + 17) { it.toByte() }
    private val expected = MessageDigest.getInstance("SHA-256").digest(data)

    @Test fun checksAllBytes() {
        var read = 0
        verifyWrittenChd(data.inputStream(), expected) { read += it }
        assertEquals(data.size, read)
    }

    @Test fun rejectsCorruptionAndTruncation() {
        assertThrows(IOException::class.java) {
            verifyWrittenChd(data.copyOf(data.size - 1).inputStream(), expected) {}
        }
        data[0] = 1
        assertThrows(IOException::class.java) { verifyWrittenChd(data.inputStream(), expected) {} }
    }
}
