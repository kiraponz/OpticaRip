package com.kira3.imageripping.scsi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesTest {

    @Test
    fun inquiry() {
        val data = ByteArray(36).apply {
            this[0] = 0x05
            "MATSHITA".toByteArray().copyInto(this, 8)
            "DVD-RAM UJ8E2   ".toByteArray().copyInto(this, 16)
            "1.00".toByteArray().copyInto(this, 32)
        }
        val inquiry = InquiryData.parse(data)
        assertTrue(inquiry.isOpticalDrive)
        assertEquals("MATSHITA", inquiry.vendor)
        assertEquals("DVD-RAM UJ8E2", inquiry.product)
        assertEquals("1.00", inquiry.revision)
    }

    @Test
    fun tocWithDataAndAudioTracks() {
        // 2トラック + リードアウト: ヘッダ4 + 8×3 = 28バイト、データ長フィールドは26
        val data = byteArrayOf(
            0, 26, 1, 2,
            0, 0x14, 1, 0, 0, 0, 0, 0, // #1 データ LBA 0
            0, 0x10, 2, 0, 0, 0, 0x2E, -32, // #2 音声 LBA 12000
            0, 0x10, -86, 0, 0, 0, 0x75, 0x30, // リードアウト LBA 30000
        )
        val toc = Toc.parse(data)
        assertEquals(2, toc.tracks.size)
        assertTrue(toc.tracks[0].isData)
        assertFalse(toc.tracks[1].isData)
        assertEquals(12000, toc.tracks[1].lba)
        assertEquals(12000, toc.lengthOf(toc.tracks[0]))
        assertEquals(18000, toc.lengthOf(toc.tracks[1]))
        assertEquals(30000, toc.leadOut!!.lba)
    }

    @Test
    fun rawSectorHeader() {
        val sector = ByteArray(RawSector.SIZE).apply {
            for (i in 1..10) this[i] = -1
            // LBA 16 = 絶対時間 00:02:16 (BCD)
            this[12] = 0x00
            this[13] = 0x02
            this[14] = 0x16
            this[15] = 1
            this[16] = 1
            "CD001".toByteArray().copyInto(this, 17)
        }
        assertTrue(RawSector.hasSync(sector))
        assertEquals(1, RawSector.mode(sector))
        assertEquals(16, RawSector.headerLba(sector))
        assertEquals(16, RawSector.userDataOffset(sector))
        assertTrue(IsoVolumeDescriptor.parsePrimary(sector, 16) != null)
    }

    @Test
    fun audioSectorHasNoSync() {
        assertNull(RawSector.mode(ByteArray(RawSector.SIZE) { 0x11 }))
    }

    @Test
    fun msf() {
        assertEquals("00:02:00", lbaToMsf(0))
        assertEquals("01:00:00", lbaToMsf(4350))
    }

    @Test
    fun sense() {
        val sense = SenseData.parse(ByteArray(18).apply {
            this[0] = 0x70
            this[2] = 0x06
            this[12] = 0x28
        })!!
        assertTrue(sense.isUnitAttention)
    }
}
