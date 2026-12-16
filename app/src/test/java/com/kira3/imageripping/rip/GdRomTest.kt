package com.kira3.imageripping.rip

import com.kira3.imageripping.drive.GdRipOutcome
import com.kira3.imageripping.drive.GdRomDriver
import com.kira3.imageripping.drive.GdTrackInfo
import com.kira3.imageripping.drive.Gt40nGdRomDriver
import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.InquiryData
import com.kira3.imageripping.scsi.RawSector
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32

class GdRomTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun sha1Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(it) }

    private fun crc32Hex(data: ByteArray): String =
        "%08x".format(CRC32().apply { update(data) }.value)

    @Test
    fun writeBufferSdramEnforcesSafetyConstraints() {
        val cdb = Cdb.writeBufferSdram(0x0A46C0, 64)
        assertEquals(0x3B, cdb[0].toInt() and 0xFF)
        assertEquals(0x02, cdb[1].toInt() and 0xFF) // volatile SDRAM only
        assertEquals(0x00, cdb[2].toInt() and 0xFF)

        // Non-16-byte aligned offset or length must throw
        assertTrue(runCatching { Cdb.writeBufferSdram(0x0A46C4, 16) }.isFailure)
        assertTrue(runCatching { Cdb.writeBufferSdram(0x0A46C0, 12) }.isFailure)
        // Out of 1 MB SDRAM bounds must throw
        assertTrue(runCatching { Cdb.writeBufferSdram(0x100000, 16) }.isFailure)
        assertTrue(runCatching { Cdb.writeBufferSdram(0x0FFFF0, 32) }.isFailure)
    }

    @Test
    fun matchesOnlyGt40nFw100() {
        assertTrue(Gt40nGdRomDriver.matches(InquiryData(5, "HL-DT-ST", "DVDRAM GT40N", "1.00")))
        assertFalse(Gt40nGdRomDriver.matches(InquiryData(5, "HL-DT-ST", "DVDRAM GT40N", "1.01")))
        assertFalse(Gt40nGdRomDriver.matches(InquiryData(5, "ASUS", "DRW-24D5MT", "1.00")))
    }

    @Test
    fun decodesExtendedBcdMsfFrames() {
        // 99:59:74 -> 449,999
        assertEquals(449_999, Gt40nGdRomDriver.msfBytesToFrame(byteArrayOf(0x99.toByte(), 0x59, 0x74), 0))
        // A0:00:00 (100:00:00) -> 450,000
        assertEquals(450_000, Gt40nGdRomDriver.msfBytesToFrame(byteArrayOf(0xA0.toByte(), 0x00, 0x00), 0))
        // B0:00:00 (110:00:00) -> 495,000
        assertEquals(495_000, Gt40nGdRomDriver.msfBytesToFrame(byteArrayOf(0xB0.toByte(), 0x00, 0x00), 0))
        // C2:03:74 (122:03:74) -> 549,299
        assertEquals(549_299, Gt40nGdRomDriver.msfBytesToFrame(byteArrayOf(0xC2.toByte(), 0x03, 0x74), 0))
        // Invalid frame >= 75
        assertNull(Gt40nGdRomDriver.msfBytesToFrame(byteArrayOf(0x10, 0x00, 0x75), 0))
    }

    @Test
    fun mn103sStubsMatchSwirlRipReferenceExactly() {
        // Reference SHA-256 digests computed from kiraponz/swirlrip-gt40n swirlrip_gt40n.py
        assertEquals(
            "5878dc1280d42f9dcce6b502dc7edd91f6f79a6d9b749656afcf433823c29fe1",
            sha256Hex(Gt40nGdRomDriver.buildCpuaD1Stub()),
        )
        assertEquals(
            "52178a8a4446c685d7a38f16c2b2f866d998ef211d196f8756e9a8068ee61429",
            sha256Hex(Gt40nGdRomDriver.buildCpubRomCopyStub(0x400179EB, 0x4000B82A, 0x888F4800.toInt(), 704)),
        )
        assertEquals(
            "77e1a60f411a7cc82dc0d0d2fd1c0175c26dca38cf788dbd45261d920478278f",
            sha256Hex(Gt40nGdRomDriver.buildPerSectorCb()),
        )
        assertEquals(
            "ff2b18bcd922aa927828225853be515b71d2c3ea39553e1396db5f1d7d06c951",
            sha256Hex(Gt40nGdRomDriver.buildNo495kWrapBcc()),
        )
        assertEquals(
            "44928460840d7469c209618672ac2d28c7a6c0262f0a4f44e1fd565e52c5c7ce",
            sha256Hex(Gt40nGdRomDriver.buildIncMsfC9()),
        )
        assertEquals(
            "9efa40e9abfd44070b16545422d3e537a555de816f5e6c945432fb405bbf91bb",
            sha256Hex(Gt40nGdRomDriver.buildArmViaAa8Stub(0x400179EB)),
        )
        assertEquals(
            "5ca325a057d4aa26bcae2b8d70e0e1a3103dd7f9b077252517e7d4491c70d278",
            sha256Hex(Gt40nGdRomDriver.buildRestoreC0cStub(0x400179EB)),
        )
    }

    @Test
    fun blankMode1MatchesSwirlRipReferenceAndPassesCdEcc() {
        val sec = DreamcastRedump.blankMode1(45_000)
        assertEquals(RawSector.SIZE, sec.size)
        assertTrue(CdEcc.hasSync(sec, 0))
        assertTrue(CdEcc.verify(sec, 0))
        assertEquals(
            "ff24e7494c16a5f4790ac52ca5503de848c3e2cf191df73d97022928ab6ff37f",
            sha256Hex(sec),
        )
    }

    @Test
    fun computeGapsAndBuildDreamcastCue() {
        val tracks = listOf(
            GdTrackInfo(1, 4, 0, 9),
            GdTrackInfo(2, 0, 12, 19),
            GdTrackInfo(3, 4, 45_000, 45_009),
        )
        val entry = DreamcastDatEntry(
            dat = "Sega - Dreamcast",
            game = "Test Game (Japan)",
            tracks = listOf(
                DatRom("Test Game (Japan)", "Test Game (Japan) (Track 1).bin", 10L * 2352, "", ""),
                DatRom("Test Game (Japan)", "Test Game (Japan) (Track 2).bin", 10L * 2352, "", ""),
                DatRom("Test Game (Japan)", "Test Game (Japan) (Track 3).bin", 10L * 2352, "", ""),
            ),
            cue = null,
        )
        val gaps = DreamcastRedump.computeGaps(tracks, entry)
        assertNotNull(gaps)
        assertArrayEquals(intArrayOf(0, 2, 0), gaps)

        val cue = DreamcastRedump.buildCue(tracks, gaps!!, entry.tracks.map { it.name })
        assertTrue(cue.contains("REM SINGLE-DENSITY AREA\r\n"))
        assertTrue(cue.contains("REM HIGH-DENSITY AREA\r\n"))
        assertTrue(cue.contains("  TRACK 02 AUDIO\r\n    INDEX 00 00:00:00\r\n    INDEX 01 00:00:02\r\n"))
    }

    @Test
    fun alignAudioFindsPositiveAndNegativeSampleShifts() {
        // Negative shift (-12 samples = -48 bytes): raw starts 48 bytes early (has 48 leading zeros)
        val audioA = ByteArray(4 * 2352) { ((it * 31 + 7) and 0xFF).toByte() }.also {
            it.fill(0, it.size - 48, it.size)
        }
        val itemA = DatRom("Game", "Track 2.bin", audioA.size.toLong(), crc32Hex(audioA), sha1Hex(audioA))
        val rawEarly = ByteArray(audioA.size)
        audioA.copyInto(rawEarly, destinationOffset = 48, startIndex = 0, endIndex = audioA.size - 48)
        val alignedNeg = DreamcastRedump.alignAudio(rawEarly, itemA, gapSectors = 0, maxSamples = 64)
        assertNotNull(alignedNeg)
        assertEquals(-12, alignedNeg!!.second)
        assertArrayEquals(audioA, alignedNeg.first)

        // Positive shift (+12 samples = +48 bytes): raw starts 48 bytes late (first 48 bytes of audioB are zero)
        val audioB = ByteArray(4 * 2352) { ((it * 17 + 3) and 0xFF).toByte() }.also {
            it.fill(0, 0, 48)
        }
        val itemB = DatRom("Game", "Track 2.bin", audioB.size.toLong(), crc32Hex(audioB), sha1Hex(audioB))
        val rawLate = ByteArray(audioB.size)
        audioB.copyInto(rawLate, destinationOffset = 0, startIndex = 48, endIndex = audioB.size)
        val alignedPos = DreamcastRedump.alignAudio(rawLate, itemB, gapSectors = 0, maxSamples = 64)
        assertNotNull(alignedPos)
        assertEquals(12, alignedPos!!.second)
        assertArrayEquals(audioB, alignedPos.first)
    }

    private class MemoryOutputTarget : OutputTarget {
        val files = linkedMapOf<String, ByteArray>()
        private val pending = linkedMapOf<String, ByteArrayOutputStream>()

        override fun exists(fileName: String) = fileName in files
        override fun create(fileName: String, mimeType: String, replace: Boolean): OutputStream =
            ByteArrayOutputStream().also { pending[fileName] = it }
        override fun openCreated(fileName: String): InputStream =
            ByteArrayInputStream(pending.getValue(fileName).toByteArray())
        override fun rename(fileName: String, newName: String, replace: Boolean) {
            pending.remove(fileName)?.let { pending[newName] = it }
        }
        override fun commit() {
            pending.forEach { (k, v) -> files[k] = v.toByteArray() }
            pending.clear()
        }
        override fun deleteCreated() {
            pending.clear()
        }
    }

    @Test
    fun gdRomRipSessionConvertsToRedumpAndFallsBackToGdi() = runBlocking {
        val t1Data = ByteArray(2 * 2352) { 0x11 }
        val t2Data = ByteArray(2 * 2352) { 0x22 }
        val t3Data = ByteArray(2 * 2352) { 0x33 }
        val tracks = listOf(
            GdTrackInfo(1, 4, 0, 1),
            GdTrackInfo(2, 0, 2, 3),
            GdTrackInfo(3, 4, 45_000, 45_001),
        )
        val fakeDriver = object : GdRomDriver {
            override val displayName = "Fake GT40N"
            override fun probeSupport(log: (String) -> Unit) = true
            override suspend fun ripFullDisc(
                outDir: File,
                log: (String) -> Unit,
                onProgress: (String, Long, Long) -> Unit,
            ): GdRipOutcome {
                File(outDir, "track01.bin").writeBytes(t1Data)
                File(outDir, "track02.raw").writeBytes(t2Data)
                File(outDir, "track03.bin").writeBytes(t3Data)
                Gt40nGdRomDriver.writeGdiFile(File(outDir, "disc.gdi"), tracks)
                return GdRipOutcome(tracks, emptyList(), 16)
            }
            override suspend fun readLdTrack2WithPregap(startLba: Int, endLba: Int, log: (String) -> Unit) = t2Data
            override suspend fun readHdRange(startLba: Int, endExcl: Int, dataMode: Boolean, log: (String) -> Unit) = ByteArray(0)
        }

        // 1. Without DAT -> saves GDI format
        val gdiOut = MemoryOutputTarget()
        val gdiResult = GdRomRipSession(
            driver = fakeDriver,
            output = gdiOut,
            tempDir = tempFolder.root,
            detectedName = "HDR-0028",
            log = {},
            onProgress = {},
            confirmOverwrite = { _, _ -> OverwriteChoice.OVERWRITE },
            redump = null,
        ).run()
        assertEquals("HDR-0028", gdiResult.name)
        assertNull(gdiResult.redump)
        assertTrue("HDR-0028/disc.gdi" in gdiOut.files)
        assertTrue("HDR-0028/track01.bin" in gdiOut.files)
        assertTrue("HDR-0028/track02.raw" in gdiOut.files)
        assertTrue("HDR-0028/track03.bin" in gdiOut.files)

        // 2. With matching DAT -> saves Redump BIN/CUE with Redump title
        val game = "Test Dreamcast (Japan)"
        val dat = Dat(
            name = "Sega - Dreamcast",
            version = "2026",
            roms = listOf(
                DatRom(game, "$game (Track 1).bin", t1Data.size.toLong(), crc32Hex(t1Data), sha1Hex(t1Data)),
                DatRom(game, "$game (Track 2).bin", t2Data.size.toLong(), crc32Hex(t2Data), sha1Hex(t2Data)),
                DatRom(game, "$game (Track 3).bin", t3Data.size.toLong(), crc32Hex(t3Data), sha1Hex(t3Data)),
            ),
        )
        val redumpOut = MemoryOutputTarget()
        val redumpResult = GdRomRipSession(
            driver = fakeDriver,
            output = redumpOut,
            tempDir = tempFolder.root,
            detectedName = "HDR-0028",
            log = {},
            onProgress = {},
            confirmOverwrite = { _, _ -> OverwriteChoice.OVERWRITE },
            redump = RedumpIndex(listOf(dat)),
            useRedumpNames = true,
        ).run()
        assertEquals(game, redumpResult.name)
        assertEquals(RedumpMatch.Verified(game, "Sega - Dreamcast"), redumpResult.redump)
        assertTrue("$game/$game.cue" in redumpOut.files)
        assertTrue("$game/$game (Track 1).bin" in redumpOut.files)
        assertTrue("$game/$game (Track 2).bin" in redumpOut.files)
        assertTrue("$game/$game (Track 3).bin" in redumpOut.files)
    }

    @Test
    fun gdiParserParsesStandardAndQuotedLines() {
        val text = """
            5
            1 0 4 2352 track01.bin 0
            2 2530 0 2352 track02.raw 0
            3 45000 4 2352 "track 03.bin" 0
        """.trimIndent()
        val entries = GdiParser.parse(text)
        assertEquals(3, entries.size)
        assertEquals(GdiEntry(1, 0, 4, 2352, "track01.bin"), entries[0])
        assertEquals(GdiEntry(2, 2530, 0, 2352, "track02.raw"), entries[1])
        assertEquals(GdiEntry(3, 45000, 4, 2352, "track 03.bin"), entries[2])
    }

    @Test
    fun offlineGdiToRedumpConverterHandlesShiftedAudioAndOverlap() = runBlocking {
        // 5-track layout mimicking multi-track GD-ROM with shifted audio overlap
        val t1Data = ByteArray(2 * 2352) { 0x11 }
        val t2True = ByteArray(4 * 2352) { ((it * 13 + 1) and 0xFF).toByte() }.also {
            it.fill(0, 0, 2 * 2352 + 48) // 2-sector INDEX 00 silence + 12-sample shift headroom
        }
        val t2Raw = ByteArray(2 * 2352).also {
            t2True.copyInto(it, 0, 2 * 2352 + 48, 4 * 2352)
        }
        val t3Data = ByteArray(2 * 2352) { 0x33 }
        val t4True = ByteArray(4 * 2352) { ((it * 29 + 5) and 0xFF).toByte() }.also {
            it.fill(0, 0, 1 * 2352 + 48) // 1-sector INDEX 00 silence + 12-sample shift headroom
        }
        // Track 4 in GDI is 4 sectors (3 sectors in Redump Track 4 + 1 sector overlap into Track 5)
        val t4OverlapTrue = ByteArray(1 * 2352) { ((it * 7 + 2) and 0xFF).toByte() }
        val t4FullTrue = t4True.copyOfRange(1 * 2352, 4 * 2352) + t4OverlapTrue
        val t4Raw = ByteArray(4 * 2352).also {
            t4FullTrue.copyInto(it, 0, 48, t4FullTrue.size)
        }
        val t5Body = ByteArray(2 * 2352) { 0x55 }
        val t5Redump = t4OverlapTrue + DreamcastRedump.blankMode1(45_007) + t5Body

        val game = "Offline Test (Japan)"
        val dat = Dat(
            name = "Sega - Dreamcast",
            version = "2026",
            roms = listOf(
                DatRom(game, "$game (Track 1).bin", t1Data.size.toLong(), crc32Hex(t1Data), sha1Hex(t1Data)),
                DatRom(game, "$game (Track 2).bin", t2True.size.toLong(), crc32Hex(t2True), sha1Hex(t2True)),
                DatRom(game, "$game (Track 3).bin", t3Data.size.toLong(), crc32Hex(t3Data), sha1Hex(t3Data)),
                DatRom(game, "$game (Track 4).bin", t4True.size.toLong(), crc32Hex(t4True), sha1Hex(t4True)),
                DatRom(game, "$game (Track 5).bin", t5Redump.size.toLong(), crc32Hex(t5Redump), sha1Hex(t5Redump)),
            ),
        )

        val bytesByName = mapOf(
            "track01.bin" to t1Data,
            "track02.raw" to t2Raw,
            "track03.bin" to t3Data,
            "track04.raw" to t4Raw,
            "track05.bin" to t5Body,
        )
        fun fakeTrack(num: Int, start: Int, ctrl: Int, name: String) = GdiTrackSource(
            number = num,
            startLba = start,
            control = ctrl,
            sectorSize = 2352,
            name = name,
            size = bytesByName.getValue(name).size.toLong(),
            open = { ByteArrayInputStream(bytesByName.getValue(name)) },
        )
        val gdi = GdiSource(
            name = "HDR-TEST",
            tracks = listOf(
                fakeTrack(1, 0, 4, "track01.bin"),
                fakeTrack(2, 4, 0, "track02.raw"),
                fakeTrack(3, 45_000, 4, "track03.bin"),
                fakeTrack(4, 45_003, 0, "track04.raw"),
                fakeTrack(5, 45_008, 4, "track05.bin"),
            ),
        )

        val out = MemoryOutputTarget()
        val result = GdiToRedumpConverter(
            output = out,
            tempDir = tempFolder.root,
            redump = RedumpIndex(listOf(dat)),
            useRedumpNames = true,
            log = {},
            onProgress = {},
            confirmOverwrite = { _, _ -> OverwriteChoice.OVERWRITE },
        ).convert(gdi)

        assertEquals(game, result.name)
        assertEquals(RedumpMatch.Verified(game, "Sega - Dreamcast"), result.redump)
        assertTrue("$game/$game.cue" in out.files)
        assertArrayEquals(t5Redump, out.files["$game/$game (Track 5).bin"])
    }

    @Test
    fun gdRomCueAndGdiPlanProduceValidChgdMetadataAndChd() {
        val cue = """
            REM SINGLE-DENSITY AREA
            FILE "Game (Track 1).bin" BINARY
              TRACK 01 MODE1/2352
                INDEX 01 00:00:00
            FILE "Game (Track 2).bin" BINARY
              TRACK 02 AUDIO
                INDEX 00 00:00:00
                INDEX 01 00:02:00
            REM HIGH-DENSITY AREA
            FILE "Game (Track 3).bin" BINARY
              TRACK 03 MODE1/2352
                INDEX 01 00:00:00
        """.trimIndent()
        assertTrue(CueParser.isGdRomCue(cue))

        val cueSizes = mapOf(
            "Game (Track 1).bin" to 2380,
            "Game (Track 2).bin" to 3599, // 150 pregap + 3449 audio -> LD ends at 5979
            "Game (Track 3).bin" to 10,
        )
        val cuePlan = ChdEncoder.plan(CueParser.parse(cue), isGdRom = true, fileFrames = cueSizes::getValue)
        assertEquals(3, cuePlan.size)
        assertEquals(0, cuePlan[0].padFrames)
        assertEquals(45_000 - (2380 + 3599), cuePlan[1].padFrames)
        assertEquals(45_000 - 2380, cuePlan[1].frames)
        assertEquals(3599, cuePlan[1].fileFrames)
        assertEquals("CHGD", cuePlan[1].metadata().tag)
        val meta2 = String(cuePlan[1].metadata().data, Charsets.US_ASCII)
        assertTrue(meta2.contains("PAD:${45_000 - 5979}"))
        assertTrue(meta2.contains("PREGAP:150 PGTYPE:VAUDIO"))

        // GDI plan with virtual pregap on Track 2 and Track 4, PAD to 45000 on Track 2
        val gdiEntries = listOf(
            GdiEntry(1, 0, 4, 2352, "track01.bin"),
            GdiEntry(2, 2530, 0, 2352, "track02.raw"),
            GdiEntry(3, 45_000, 4, 2352, "track03.bin"),
            GdiEntry(4, 45_160, 0, 2352, "track04.raw"),
        )
        val gdiSizes = mapOf(
            "track01.bin" to 2380,
            "track02.raw" to 3449,
            "track03.bin" to 10,
            "track04.raw" to 12,
        )
        val gdiPlan = ChdEncoder.planGdi(gdiEntries, gdiSizes::getValue)
        assertEquals(150, gdiPlan[1].pregap)
        assertFalse(gdiPlan[1].pregapStored)
        assertEquals(45_000 - (2380 + 3449), gdiPlan[1].padFrames)
        assertEquals(150, gdiPlan[3].pregap)
        assertEquals(0, gdiPlan[3].padFrames)
        assertTrue(String(gdiPlan[1].metadata().data, Charsets.US_ASCII).contains("PGTYPE:AUDIO"))

        // Encode a small GD-ROM CHD and verify header + CHGD metadata tag
        val smallPlan = listOf(
            CdTrackPlan(1, "MODE1/2352", "t1.bin", 0, 4, 0, false, isGdRom = true, padFrames = 0),
            CdTrackPlan(2, "AUDIO", "t2.bin", 0, 12, 0, false, isGdRom = true, padFrames = 8),
            CdTrackPlan(3, "MODE1/2352", "t3.bin", 0, 4, 0, false, isGdRom = true, padFrames = 0),
        )
        val trackData = mapOf(
            "t1.bin" to ByteArray(4 * 2352) { 0x11 },
            "t2.bin" to ByteArray(4 * 2352) { 0x22 },
            "t3.bin" to ByteArray(4 * 2352) { 0x33 },
        )
        val chdOut = ByteArrayOutputStream()
        val tmp = File(tempFolder.root, "gd.tmp")
        ChdEncoder.encodeCd(smallPlan, { ByteArrayInputStream(trackData.getValue(it)) }, tmp, chdOut)
        val chdBytes = chdOut.toByteArray()
        assertEquals("MComprHD", String(chdBytes, 0, 8, Charsets.US_ASCII))
        assertTrue(String(chdBytes, Charsets.ISO_8859_1).contains("CHGD"))
        assertTrue(String(chdBytes, Charsets.ISO_8859_1).contains("PAD:8"))
    }
}
