package com.kira3.imageripping.rip

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Random
import java.util.zip.Inflater

/** libchdr の読み方に沿って書いた、検証用の最小のCHD v5リーダー。 */
private class TestChdReader(private val file: ByteArray) {
    private val header = ByteBuffer.wrap(file)
    val codec = String(file, 16, 4, Charsets.US_ASCII)
    val logicalBytes = header.getLong(32)
    private val mapOffset = header.getLong(40).toInt()
    private val metaOffset = header.getLong(48).toInt()
    val hunkBytes = header.getInt(56)
    val unitBytes = header.getInt(60)
    val rawSha1 = file.copyOfRange(64, 84)
    val sha1 = file.copyOfRange(84, 104)
    val hunkCount = ((logicalBytes + hunkBytes - 1) / hunkBytes).toInt()

    private class Entry(val type: Int, val length: Int, val offset: Long, val crc: Int)
    private val entries: List<Entry>

    init {
        assertEquals("MComprHD", String(file, 0, 8, Charsets.US_ASCII))
        assertEquals(124, header.getInt(8))
        assertEquals(5, header.getInt(12))
        entries = decodeMap()
    }

    fun metadata(): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        var at = metaOffset
        while (at != 0) {
            val tag = String(file, at, 4, Charsets.US_ASCII)
            val length = header.getInt(at + 4) and 0xFFFFFF
            val next = header.getLong(at + 8).toInt()
            result += tag to String(file, at + 16, length, Charsets.US_ASCII)
            at = next
        }
        return result
    }

    fun metadataWithFlags(): List<Int> {
        val flags = mutableListOf<Int>()
        var at = metaOffset
        while (at != 0) {
            flags += header.getInt(at + 4) ushr 24
            at = header.getLong(at + 8).toInt()
        }
        return flags
    }

    fun hunk(index: Int): ByteArray {
        val e = entries[index]
        val src = file.copyOfRange(e.offset.toInt(), e.offset.toInt() + e.length)
        val out = when (e.type) {
            0 -> if (codec == "cdzl") cdzl(src) else inflate(src, hunkBytes)
            4 -> src
            else -> error("type ${e.type}")
        }
        assertEquals("hunk $index CRC", e.crc, Crc16.of(out))
        return out
    }

    fun logical(): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0 until hunkCount) out.write(hunk(i))
        return out.toByteArray().copyOf(logicalBytes.toInt())
    }

    private fun inflate(src: ByteArray, size: Int): ByteArray {
        val inflater = Inflater(true)
        inflater.setInput(src)
        val out = ByteArray(size)
        var n = 0
        while (n < size && !inflater.finished()) n += inflater.inflate(out, n, size - n)
        assertEquals(size, n)
        return out
    }

    private fun cdzl(src: ByteArray): ByteArray {
        val frames = hunkBytes / 2448
        val ecc = (frames + 7) / 8
        val base = ((src[ecc].toInt() and 0xFF) shl 8) or (src[ecc + 1].toInt() and 0xFF)
        val main = inflate(src.copyOfRange(ecc + 2, ecc + 2 + base), frames * 2352)
        val sub = inflate(src.copyOfRange(ecc + 2 + base, src.size), frames * 96)
        val out = ByteArray(hunkBytes)
        for (i in 0 until frames) {
            if (src[i / 8].toInt() and (1 shl (i % 8)) != 0) CdEcc.restore(main, i * 2352)
            System.arraycopy(main, i * 2352, out, i * 2448, 2352)
            System.arraycopy(sub, i * 96, out, i * 2448 + 2352, 96)
        }
        return out
    }

    private class Bits(val data: ByteArray, var pos: Int) {
        var bit = 0
        fun read(n: Int): Int {
            var v = 0
            repeat(n) {
                v = (v shl 1) or ((data[pos].toInt() ushr (7 - bit)) and 1)
                if (++bit == 8) { bit = 0; pos++ }
            }
            return v
        }
    }

    private fun decodeMap(): List<Entry> {
        val mapbytes = header.getInt(mapOffset)
        val firstOffset = (0 until 6).fold(0L) { acc, i -> (acc shl 8) or (file[mapOffset + 4 + i].toLong() and 0xFF) }
        val mapCrc = header.getShort(mapOffset + 10).toInt() and 0xFFFF
        val lengthBits = file[mapOffset + 12].toInt()
        val bits = Bits(file.copyOfRange(mapOffset + 16, mapOffset + 16 + mapbytes), 0)

        // ハフマン木（libchdr の huffman_import_tree_rle と huffman_assign_canonical_codes）
        val lengths = IntArray(16)
        var node = 0
        while (node < 16) {
            val v = bits.read(4)
            if (v != 1) lengths[node++] = v
            else {
                val rep = bits.read(4)
                if (rep == 1) lengths[node++] = 1
                else { val r = rep + 3; val last = lengths[node - 1]; repeat(r) { lengths[node++] = last } }
            }
        }
        val histo = IntArray(33)
        lengths.forEach { histo[it]++ }
        var curStart = 0
        for (len in 32 downTo 1) {
            val next = (curStart + histo[len]) shr 1
            if (len != 1) assertEquals(curStart + histo[len], next * 2)
            histo[len] = curStart
            curStart = next
        }
        val codes = IntArray(16) { if (lengths[it] != 0) histo[lengths[it]]++ else 0 }
        fun decode(): Int {
            var code = 0
            for (len in 1..8) {
                code = (code shl 1) or bits.read(1)
                for (s in 0 until 16) if (lengths[s] == len && codes[s] == code) return s
            }
            error("bad code")
        }

        val types = IntArray(hunkCount) { decode() }
        var offset = firstOffset
        val raw = ByteBuffer.allocate(12 * hunkCount)
        val result = (0 until hunkCount).map { i ->
            val type = types[i]
            val length = if (type == 4) hunkBytes else bits.read(lengthBits)
            val crc = bits.read(16)
            raw.put(type.toByte()).put((length ushr 16).toByte()).put((length ushr 8).toByte()).put(length.toByte())
            for (s in 40 downTo 0 step 8) raw.put((offset ushr s).toByte())
            raw.putShort(crc.toShort())
            Entry(type, length, offset, crc).also { offset += length }
        }
        assertEquals("マップのCRC", mapCrc, Crc16.of(raw.array()))
        return result
    }
}

class ChdTest {
    @get:Rule val folder = TemporaryFolder()

    private fun sha1(data: ByteArray) = MessageDigest.getInstance("SHA-1").digest(data)

    private fun frame(main: ByteArray) = main + ByteArray(96)

    @Test
    fun crc16MatchesCcittCheckValue() {
        assertEquals(0x29B1, Crc16.of("123456789".toByteArray()))
    }

    @Test
    fun dvdRoundTrip() {
        val random = Random(1)
        // 圧縮できる部分と、できない部分、最後の端数の hunk を混ぜる
        val iso = ByteArray(2048 * 40 + 2048 * 3).also { data ->
            random.nextBytes(data)
            data.fill(7, 0, 2048 * 10)
        }
        val out = ByteArrayOutputStream()
        var expectedSize = 0L
        ChdEncoder.encodeDvd(ByteArrayInputStream(iso), iso.size.toLong(), folder.newFile(), out, onSize = {
            assertEquals(0, out.size())
            expectedSize = it
        })
        assertEquals(out.size().toLong(), expectedSize)
        val reader = TestChdReader(out.toByteArray())
        assertEquals("zlib", reader.codec)
        assertEquals(iso.size.toLong(), reader.logicalBytes)
        assertEquals(2048, reader.unitBytes)
        assertEquals(0, reader.hunkBytes % 2048)
        assertArrayEquals(iso, reader.logical())
        assertArrayEquals(sha1(iso), reader.rawSha1)
        assertEquals(listOf("DVD " to "\u0000"), reader.metadata())
        assertTrue(out.size() < iso.size)
    }

    @Test
    fun dvdRejectsPartialSector() {
        val result = runCatching {
            ChdEncoder.encodeDvd(ByteArrayInputStream(ByteArray(2049)), 2049, folder.newFile(), ByteArrayOutputStream())
        }
        assertTrue(result.exceptionOrNull() is RipException)
    }

    @Test
    fun cdRoundTripWithPregapAndPadding() {
        val data = ByteArray(2352 * 21) { (it % 251).toByte() }                  // トラック1: 21セクタ（4の倍数でない）
        val audio = ByteArray(2352 * 17) { (it * 7).toByte() }                    // トラック2: 先頭の2セクタがプリギャップ
        val cue = """
            FILE "a (Track 1).bin" BINARY
              TRACK 01 MODE1/2352
                INDEX 01 00:00:00
            FILE "a (Track 2).bin" BINARY
              TRACK 02 AUDIO
                INDEX 00 00:00:00
                INDEX 01 00:00:02
        """.trimIndent()
        val files = mapOf("a (Track 1).bin" to data, "a (Track 2).bin" to audio)
        val plan = ChdEncoder.plan(CueParser.parse(cue)) { files.getValue(it).size / 2352 }
        assertEquals(listOf(21, 17), plan.map { it.frames })
        assertEquals(listOf(0, 2), plan.map { it.pregap })

        val out = ByteArrayOutputStream()
        ChdEncoder.encodeCd(plan, { ByteArrayInputStream(files.getValue(it)) }, folder.newFile(), out)
        val reader = TestChdReader(out.toByteArray())

        assertEquals("cdzl", reader.codec)
        assertEquals(2448 * 8, reader.hunkBytes)
        assertEquals(2448, reader.unitBytes)
        // 各トラックは4フレームの倍数に揃えて置く: 24 + 20 フレーム
        assertEquals(2448L * 44, reader.logicalBytes)
        assertEquals(
            listOf(
                "CHT2" to "TRACK:1 TYPE:MODE1_RAW SUBTYPE:NONE FRAMES:21 PREGAP:0 PGTYPE:MODE1_RAW PGSUB:NONE POSTGAP:0\u0000",
                "CHT2" to "TRACK:2 TYPE:AUDIO SUBTYPE:NONE FRAMES:17 PREGAP:2 PGTYPE:VAUDIO PGSUB:NONE POSTGAP:0\u0000",
            ),
            reader.metadata(),
        )
        assertEquals(listOf(1, 1), reader.metadataWithFlags())

        val expected = ByteArrayOutputStream()
        for (i in 0 until 21) expected.write(frame(data.copyOfRange(i * 2352, (i + 1) * 2352)))
        expected.write(ByteArray(2448 * 3))
        for (i in 0 until 17) {
            // 音声はバイト順を入れ替えて格納する
            val sector = audio.copyOfRange(i * 2352, (i + 1) * 2352)
            for (k in sector.indices step 2) { val t = sector[k]; sector[k] = sector[k + 1]; sector[k + 1] = t }
            expected.write(frame(sector))
        }
        expected.write(ByteArray(2448 * 3))
        assertArrayEquals(expected.toByteArray(), reader.logical())
        assertArrayEquals(sha1(expected.toByteArray()), reader.rawSha1)
    }

    /** 同期バイト・ヘッダ・データ・EDC（中身は任意）を持つセクタに、正しいECCを付ける。 */
    private fun dataSector(mode: Int, seed: Int): ByteArray {
        val sector = ByteArray(2352)
        Random(seed.toLong()).nextBytes(sector)
        sector[15] = mode.toByte()
        if (mode == 1) sector.fill(0, 2068, 2076) // Mode 1 は EDC とECCの間の8バイトが0
        CdEcc.restore(sector, 0)
        return sector
    }

    @Test
    fun eccIsStrippedOnlyFromSectorsThatVerify() {
        val good1 = dataSector(1, 1)
        val good2 = dataSector(2, 2)
        val badP = dataSector(1, 3).also { it[2100] = (it[2100] + 1).toByte() }   // Pパリティが壊れている
        val badQ = dataSector(2, 4).also { it[2300] = (it[2300] + 1).toByte() }   // Qパリティが壊れている
        val noSync = dataSector(1, 5).also { it[5] = 0 }
        val sectors = listOf(good1, good2, badP, badQ, noSync)
        val data = sectors.fold(ByteArray(0)) { acc, s -> acc + s }
        val plan = ChdEncoder.plan(CueParser.parse("FILE \"a.bin\" BINARY\n TRACK 01 MODE1/2352\n  INDEX 01 00:00:00\n")) { data.size / 2352 }

        val stats = CdStats()
        val out = ByteArrayOutputStream()
        ChdEncoder.encodeCd(plan, { ByteArrayInputStream(data) }, folder.newFile(), out, stats = stats)
        val reader = TestChdReader(out.toByteArray())

        assertEquals(2L, stats.eccFrames)
        val logical = reader.logical()
        sectors.forEachIndexed { i, s ->
            assertArrayEquals("sector $i", s, logical.copyOfRange(i * 2448, i * 2448 + 2352))
        }
    }

    @Test
    fun eccRoundTripForManySectors() {
        val sectors = (0 until 64).map { dataSector(if (it % 2 == 0) 1 else 2, 100 + it) }
        sectors.forEach { assertTrue(CdEcc.verify(it, 0)) }
        val copy = sectors[0].copyOf()
        CdEcc.strip(copy, 0)
        assertTrue(!CdEcc.hasSync(copy, 0))
        CdEcc.restore(copy, 0)
        assertArrayEquals(sectors[0], copy)
    }

    @Test
    fun overallSha1CoversRawHashAndSortedMetadataHashes() {
        val iso = ByteArray(2048 * 4) { 1 }
        val out = ByteArrayOutputStream()
        ChdEncoder.encodeDvd(ByteArrayInputStream(iso), iso.size.toLong(), folder.newFile(), out)
        val reader = TestChdReader(out.toByteArray())
        val expected = MessageDigest.getInstance("SHA-1").apply {
            update(sha1(iso))
            update("DVD ".toByteArray())
            update(sha1(byteArrayOf(0)))
        }.digest()
        assertArrayEquals(expected, reader.sha1)
    }

    @Test
    fun parsesCueWithSingleBinAndPregapCommand() {
        val tracks = CueParser.parse("""
            FILE "disc.bin" BINARY
              TRACK 01 MODE2/2352
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                PREGAP 00:02:00
                INDEX 01 00:10:00
        """.trimIndent())
        val plan = ChdEncoder.plan(tracks) { 1000 }
        assertEquals(listOf(0, 750), plan.map { it.startFrame })
        assertEquals(listOf(750, 250), plan.map { it.frames })
        assertEquals(listOf(0, 150), plan.map { it.pregap })
        assertEquals(listOf(false, false), plan.map { it.pregapStored })
        assertTrue(plan[1].metadata().data.decodeToString().contains("PREGAP:150 PGTYPE:AUDIO "))
    }

    @Test
    fun rejectsUnsupportedTrackType() {
        val tracks = CueParser.parse("FILE \"a.bin\" BINARY\n  TRACK 01 MODE1/2048\n    INDEX 01 00:00:00\n")
        val result = runCatching { ChdEncoder.plan(tracks) { 100 } }
        assertTrue(result.exceptionOrNull() is RipException)
    }
}
