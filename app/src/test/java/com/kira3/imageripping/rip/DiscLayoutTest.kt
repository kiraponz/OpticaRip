package com.kira3.imageripping.rip

import com.kira3.imageripping.scsi.Toc
import com.kira3.imageripping.scsi.TocEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiscLayoutTest {

    // 実機で読んだPS1ディスクと同じ構成
    private val toc = Toc(
        1, 2,
        listOf(
            TocEntry(1, 0x04, 0),
            TocEntry(2, 0x00, 151891),
            TocEntry(TocEntry.LEAD_OUT, 0x00, 175863),
        ),
    )

    @Test
    fun pregapMovesTrackBoundary() {
        val layout = DiscLayout.build(toc, pregaps = mapOf(2 to 150), modes = mapOf(1 to 2))
        val (data, audio) = layout.tracks
        assertEquals(0, data.fileStart)
        assertEquals(151741, data.end)
        assertEquals("MODE2/2352", data.cueType)
        assertEquals(151741, audio.fileStart)
        assertEquals(175863, audio.end)
        assertEquals(150, audio.pregap)
        assertEquals(175863L, layout.totalSectors)
    }

    @Test
    fun cueSheetInRedumpStyle() {
        val layout = DiscLayout.build(toc, mapOf(2 to 150), mapOf(1 to 2))
        val expected = "FILE \"SLPS-01234 (Track 1).bin\" BINARY\r\n" +
            "  TRACK 01 MODE2/2352\r\n" +
            "    INDEX 01 00:00:00\r\n" +
            "FILE \"SLPS-01234 (Track 2).bin\" BINARY\r\n" +
            "  TRACK 02 AUDIO\r\n" +
            "    INDEX 00 00:00:00\r\n" +
            "    INDEX 01 00:02:00\r\n"
        assertEquals(expected, CueSheet.build("SLPS-01234", layout))
    }

    @Test
    fun trackFileNames() {
        assertEquals("A.bin", CueSheet.trackFileName("A", 1, 1))
        assertEquals("A (Track 2).bin", CueSheet.trackFileName("A", 2, 2))
        assertEquals("A (Track 02).bin", CueSheet.trackFileName("A", 2, 12))
    }

    private fun q(track: Int, index: Int, lba: Int): SubQ = SubQ(1, track, index, lba)

    @Test
    fun pregapFromSubchannel() {
        val index01 = 151891
        // Qが2フレームずれて返るドライブを想定（要求位置ではなくQ内の絶対アドレスで判定できること）
        val frames = (index01 - 300 until index01).map { lba ->
            val actual = lba + 2
            if (actual >= index01 - 150) q(2, 0, actual) else q(1, 1, actual)
        }
        assertEquals(150, Pregap.detect(2, index01, frames))
    }

    @Test
    fun pregapIgnoresStrayFrames() {
        val index01 = 10000
        val frames = (index01 - 300 until index01).map { lba ->
            when {
                lba == index01 - 250 -> q(2, 0, lba) // 読み違いの飛び地
                lba >= index01 - 75 -> q(2, 0, lba)
                else -> q(1, 1, lba)
            }
        }
        assertEquals(75, Pregap.detect(2, index01, frames))
    }

    @Test
    fun noPregapFrames() {
        assertNull(Pregap.detect(2, 10000, listOf(q(1, 1, 9999))))
        assertEquals(150, Pregap.fallback(previousIsData = true, isAudio = true))
        assertEquals(0, Pregap.fallback(previousIsData = false, isAudio = true))
    }

    @Test
    fun parseSubQ() {
        // トラック2 INDEX 00、絶対時間 33:45:16 (BCD)
        val bytes = byteArrayOf(0x01, 0x02, 0x00, 0, 1, 0, 0, 0x33, 0x45, 0x16, 0, 0, 0, 0, 0, 0)
        val q = SubQ.parse(bytes)
        assertEquals(1, q.adr)
        assertEquals(2, q.track)
        assertEquals(0, q.index)
        assertEquals((33 * 60 + 45) * 75 + 16 - 150, q.absoluteLba)
    }

    @Test
    fun cueReferencedFiles() {
        val cue = "FILE \"Game (Track 1).bin\" BINARY\r\n  TRACK 01 MODE2/2352\r\n    INDEX 01 00:00:00\r\n" +
            "file plain.bin binary\r\n  TRACK 02 AUDIO\r\nREM FILE \"no.bin\" BINARY\r\n"
        assertEquals(listOf("Game (Track 1).bin", "plain.bin"), CueSheet.referencedFiles(cue))
        val layout = DiscLayout.build(toc, pregaps = mapOf(2 to 150), modes = mapOf(1 to 2))
        assertEquals(listOf("X (Track 1).bin", "X (Track 2).bin"), CueSheet.referencedFiles(CueSheet.build("X", layout)))
    }
}
