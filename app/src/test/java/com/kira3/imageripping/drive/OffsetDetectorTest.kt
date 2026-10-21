package com.kira3.imageripping.drive

import com.kira3.imageripping.scsi.RawSector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OffsetDetectorTest {

    @Test
    fun scramblerTableStartsWithKnownBytes() {
        val expected = listOf(0x01, 0x80, 0x00, 0x60, 0x00, 0x28, 0x00, 0x1E)
        assertEquals(expected, Scrambler.TABLE.take(8).map { it.toInt() and 0xFF })
    }

    /** LBA [lba] の Mode 2 セクタをスクランブルした状態で作る。 */
    private fun scrambledSector(lba: Int): ByteArray {
        val abs = lba + 150
        fun bcd(v: Int) = ((v / 10) shl 4 or (v % 10)).toByte()
        val sector = ByteArray(RawSector.SIZE)
        for (i in 1..10) sector[i] = -1
        sector[12] = bcd(abs / 4500)
        sector[13] = bcd(abs / 75 % 60)
        sector[14] = bcd(abs % 75)
        sector[15] = 2
        for (i in 12 until RawSector.SIZE) {
            sector[i] = (sector[i].toInt() xor Scrambler.TABLE[i - 12].toInt()).toByte()
        }
        return sector
    }

    /** 読み取りストリームで、セクタ [address] の先頭が [lba] の読み取り開始から [position] バイト目に来る状況。 */
    private fun stream(lba: Int, address: Int, position: Int): ByteArray {
        val data = ByteArray(2 * RawSector.SIZE)
        scrambledSector(address).copyInto(data, position, 0, minOf(RawSector.SIZE, data.size - position))
        return data
    }

    @Test
    fun positiveShift() {
        // 実機で確認した +8サンプル（32バイト）のケース
        val result = OffsetDetector.analyze(stream(lba = 1000, address = 1000, position = 32), 1000)
        assertEquals(OffsetDetector.Result.Detected(32), result)
        assertEquals(8, (result as OffsetDetector.Result.Detected).samples)
    }

    @Test
    fun negativeShift() {
        // 読み取り開始位置の少し後ろに、次のセクタの先頭がある = 補正は -(2352 - 100) バイト
        val result = OffsetDetector.analyze(stream(lba = 1000, address = 1001, position = 100), 1000)
        assertEquals(OffsetDetector.Result.Detected(100 - RawSector.SIZE), result)
    }

    @Test
    fun descrambledDataIsRejected() {
        val data = ByteArray(2 * RawSector.SIZE).apply {
            for (i in 1..10) this[i] = -1
            this[12] = 0x00
            this[13] = 0x02
            this[14] = 0x00
            this[15] = 2
        }
        assertTrue(OffsetDetector.analyze(data, 0) is OffsetDetector.Result.Failed)
    }
}
