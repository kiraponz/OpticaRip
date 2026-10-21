package com.kira3.imageripping.rip

import com.kira3.imageripping.scsi.ScsiCheckConditionException
import com.kira3.imageripping.scsi.SenseData
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class RipperTest {

    private val mediumError = ScsiCheckConditionException(0xBE, SenseData(0x03, 0x11, 0x05))

    private fun sector(lba: Int, size: Int) = ByteArray(size) { lba.toByte() }

    private fun copy(
        start: Int,
        end: Int,
        read: (Int, Int) -> ByteArray,
        speeds: MutableList<Int> = mutableListOf(),
    ): Pair<ByteArray, SectorCopier> {
        val copier = SectorCopier(4, read, { speeds += it }, {}, sectorsPerRead = 3)
        val out = ByteArrayOutputStream()
        runBlocking { copier.copy(start, end, out) {} }
        return out.toByteArray() to copier
    }

    @Test
    fun copiesInChunks() {
        val calls = mutableListOf<Pair<Int, Int>>()
        val (data, copier) = copy(10, 17, { lba, n ->
            calls += lba to n
            (0 until n).fold(ByteArray(0)) { acc, i -> acc + sector(lba + i, 4) }
        })
        assertEquals(listOf(10 to 3, 13 to 3, 16 to 1), calls)
        assertArrayEquals((10 until 17).fold(ByteArray(0)) { acc, l -> acc + sector(l, 4) }, data)
        assertEquals(emptyList<Int>(), copier.badSectors)
    }

    @Test
    fun recoversSectorAtLowSpeed() {
        var failuresLeft = 4 // まとめ読み1回 + 高速リトライ3回を失敗させる
        val speeds = mutableListOf<Int>()
        val (data, copier) = copy(0, 1, { lba, n ->
            if (failuresLeft-- > 0) throw mediumError
            sector(lba, 4 * n)
        }, speeds)
        assertArrayEquals(sector(0, 4), data)
        assertEquals(emptyList<Int>(), copier.badSectors)
        assertEquals(listOf(SectorCopier.SLOW_SPEED_KBPS, 0xFFFF), speeds)
    }

    @Test
    fun unreadableSectorIsZeroFilled() {
        val (data, copier) = copy(0, 3, { lba, n ->
            if (n > 1 || lba == 1) throw mediumError
            sector(lba, 4)
        })
        assertArrayEquals(sector(0, 4) + ByteArray(4) + sector(2, 4), data)
        assertEquals(listOf(1), copier.badSectors)
    }

    @Test
    fun windowShiftsAndPads() {
        val out = ByteArrayOutputStream()
        val window = WindowOutputStream(out, skip = 3, length = 6)
        window.write(byteArrayOf(0, 1, 2, 3, 4))
        window.write(byteArrayOf(5, 6))
        window.padToEnd()
        assertArrayEquals(byteArrayOf(3, 4, 5, 6, 0, 0), out.toByteArray())
    }

    @Test
    fun windowDropsExcess() {
        val out = ByteArrayOutputStream()
        WindowOutputStream(out, skip = 0, length = 2).write(byteArrayOf(1, 2, 3))
        assertArrayEquals(byteArrayOf(1, 2), out.toByteArray())
    }

    @Test
    fun availableNameSkipsTakenNumbers() {
        val existing = setOf("A (Track 1).bin", "A (2) (Track 1).bin", "A (3).cue")
        val names = { base: String -> listOf("$base (Track 1).bin", "$base.cue") }
        assertEquals("A (4)", availableName("A", names, existing::contains))
    }

    @Test
    fun hashes() {
        val hasher = Hasher().apply { update("abc".toByteArray()) }
        val result = hasher.finish("x")
        assertEquals("352441c2", result.crc32)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", result.md5)
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", result.sha1)
    }

    @Test
    fun systemCnf() {
        assertEquals("SLPS-01234", GameId.parseSystemCnf("BOOT = cdrom:\\SLPS_012.34;1\r\nTCB = 4\r\n"))
        assertEquals("SLPM-65432", GameId.parseSystemCnf("BOOT2 = cdrom0:\\SLPM_654.32;1\n"))
        assertEquals(null, GameId.parseSystemCnf("TCB = 4"))
        assertEquals("a_b_c", GameId.sanitize("a/b:c"))
    }
}
