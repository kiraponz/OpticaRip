package com.kira3.imageripping.rip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubchannelProtectionTest {

    private fun bcd(v: Int) = ((v / 10) shl 4 or (v % 10)).toByte()

    /** トラック1・インデックス1のデータセクタの、正しい Q（CRC付き12バイト）。 */
    private fun q(lba: Int): ByteArray {
        val r = lba
        val a = lba + 150
        val q = byteArrayOf(
            0x41, 0x01, 0x01, bcd(r / 75 / 60), bcd(r / 75 % 60), bcd(r % 75), 0,
            bcd(a / 75 / 60), bcd(a / 75 % 60), bcd(a % 75), 0, 0,
        )
        val crc = RawSubQ.crc(q)
        q[10] = (crc ushr 8).toByte()
        q[11] = crc.toByte()
        return q
    }

    /** LibCrypt 風に MSF を書き換え、CRC は合わないままにした Q。 */
    private fun libcrypt(lba: Int) = q(lba).also { it[3] = (it[3].toInt() xor 0x01).toByte(); it[8] = (it[8].toInt() xor 0x10).toByte() }

    /** Q を P-W 96バイトに戻す（各バイトの bit 6 に入れ、ほかのビットにはごみを入れる）。 */
    private fun raw(q: ByteArray) = ByteArray(96) { i ->
        val bit = (q[i / 8].toInt() ushr (7 - i % 8)) and 1
        ((bit shl 6) or 0x95).toByte()
    }

    @Test
    fun crcMatchesReference() {
        // 期待値は Python の binascii.crc_hqx（CRC-16-CCITT）をビット反転したもの
        assertEquals(0x931A, RawSubQ.crc(byteArrayOf(0x41, 0x01, 0x01, 0x00, 0x00, 0x16, 0x00, 0x00, 0x02, 0x16, 0, 0)))
        assertEquals(0xB241, RawSubQ.crc(byteArrayOf(0x41, 0x01, 0x01, 0x03, 0x08, 0x05, 0x00, 0x03, 0x10, 0x05, 0, 0)))
    }

    @Test
    fun extractsQFromRawPw() {
        val q = q(1234)
        assertArrayEquals(q, RawSubQ.extract(raw(q)))
        assertTrue(RawSubQ.crcValid(q))
        assertFalse(RawSubQ.crcValid(libcrypt(1234)))
        assertEquals(1234, RawSubQ.positionLba(q))
    }

    /** [protected] のセクタだけ壊れた Q を返す読み取り。[shift] だけずれた位置の Q を返すドライブを再現する。 */
    private fun disc(protected: Set<Int>, shift: Int = 0, transient: Set<Int> = emptySet()): (Int, Int) -> ByteArray =
        { start, count ->
            (0 until count).fold(ByteArray(0)) { acc, i ->
                val lba = start + i + shift
                acc + raw(if (lba in protected || lba in transient) libcrypt(lba) else q(lba))
            }
        }

    private fun scan(read: (Int, Int) -> ByteArray, from: Int, to: Int) = SubchannelScanner().apply {
        var lba = from
        while (lba < to) {
            val n = minOf(24, to - lba)
            feed(lba, n, read(lba, n), 96, 0)
            lba += n
        }
    }

    @Test
    fun confirmsProtectionAndDropsReadErrors() {
        val protected = setOf(14105, 14110)
        val first = disc(protected, transient = setOf(14200))
        val scanner = scan(first, 14000, 14300)
        assertEquals(3, scanner.suspectCount)
        // 読み直すと、読み取りの誤りだった 14200 は正しい Q になる
        val confirmed = scanner.confirm(disc(protected))
        assertEquals(listOf(14105, 14110), confirmed.map { it.lba })
        assertArrayEquals(libcrypt(14105), confirmed[0].q)
    }

    @Test
    fun locatesProtectionWhenDriveReturnsShiftedQ() {
        val protected = setOf(14105, 14110)
        val read = disc(protected, shift = 2)
        val confirmed = scan(read, 14000, 14300).confirm(read)
        assertEquals(listOf(14105, 14110), confirmed.map { it.lba })
    }

    @Test
    fun noSuspectsOnCleanDisc() {
        val read = disc(emptySet())
        val scanner = scan(read, 0, 1000)
        assertEquals(0, scanner.suspectCount)
        assertEquals(emptyList<Int>(), scanner.confirm(read).map { it.lba })
    }

    @Test
    fun buildsSbi() {
        val q = libcrypt(14105)
        val sbi = SbiFile.build(listOf(SubchannelScanner.Suspect(14105, q)))
        // 14105 + 150 = 14255 = 03:10:05
        assertEquals("03:10:05", SbiFile.msfText(14105))
        val expected = byteArrayOf(0x53, 0x42, 0x49, 0x00, 0x03, 0x10, 0x05, 0x01) + q.copyOf(10)
        assertArrayEquals(expected, sbi)
    }
}
