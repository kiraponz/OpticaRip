package com.kira3.imageripping.rip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class CdEccTest {
    private fun sector(mode: Int) = ByteArray(CdEcc.SECTOR) { (it * 7 + 3).toByte() }.also {
        it[12] = 0x00; it[13] = 0x02; it[14] = 0x16; it[15] = mode.toByte()
    }

    private fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(it) }

    /** 既知のECCの値（以前の実装で計算したセクタのSHA-1）と一致する。 */
    @Test
    fun restoreMatchesKnownSectors() {
        val mode1 = sector(1).also { CdEcc.restore(it, 0) }
        val mode2 = sector(2).also { CdEcc.restore(it, 0) }
        assertEquals("e2351d6c33126caa589a7c89df4f668ccf73a77e", sha1(mode1))
        assertEquals("43638cf05280b501ebb1974f71ef6e0695c3d372", sha1(mode2))
    }

    @Test
    fun verifyDetectsCorruption() {
        val s = sector(1).also { CdEcc.restore(it, 0) }
        assertTrue(CdEcc.verify(s, 0))
        s[100] = (s[100].toInt() xor 1).toByte()
        assertFalse(CdEcc.verify(s, 0))
    }

    @Test
    fun mode2IgnoresHeader() {
        val a = sector(2).also { CdEcc.restore(it, 0) }
        val b = sector(2).also { it[12] = 0x55; it[13] = 0x66; it[14] = 0x77; CdEcc.restore(it, 0) }
        assertEquals(sha1(a.copyOfRange(16, CdEcc.SECTOR)), sha1(b.copyOfRange(16, CdEcc.SECTOR)))
    }
}
