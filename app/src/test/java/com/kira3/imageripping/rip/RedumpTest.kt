package com.kira3.imageripping.rip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RedumpTest {

    @get:Rule val temp = TemporaryFolder()

    private val xml = """
        <?xml version="1.0"?>
        <!DOCTYPE datafile PUBLIC "-//Logiqx//DTD ROM Management Datafile//EN" "http://www.logiqx.com/Dats/datafile.dtd">
        <datafile>
            <header>
                <name>Sony - PlayStation</name>
                <description>Sony - PlayStation - Discs (2)</description>
                <version>2026-10-01 00-00-00</version>
            </header>
            <game name="Atelier Marie (Japan)">
                <category>Games</category>
                <description>Atelier Marie (Japan)</description>
                <rom name="Atelier Marie (Japan) (Track 1).bin" size="356894832" crc="F556D1B3" md5="x" sha1="AAAA"/>
                <rom name="Atelier Marie (Japan) (Track 2).bin" size="56734944" crc="42414bc6" md5="y" sha1="bbbb"/>
                <rom name="Atelier Marie (Japan).cue" size="300" crc="1" md5="z" sha1="cccc"/>
            </game>
            <game name="Other (Japan)">
                <rom name="Other (Japan) (Track 1).bin" size="1000" crc="2" sha1="dddd"/>
                <rom name="Other (Japan) (Track 2).bin" size="56734944" crc="42414bc6" sha1="bbbb"/>
            </game>
        </datafile>
    """.trimIndent()

    private fun file(name: String, size: Long, sha1: String) = FileHashes(name, size, "", "", sha1)

    private fun index() = RedumpIndex(DatParser.read(xml.byteInputStream()))

    @Test
    fun parsesXmlWithoutFetchingDtd() {
        val dat = DatParser.read(xml.byteInputStream()).single()
        assertEquals("Sony - PlayStation", dat.name)
        assertEquals("2026-10-01 00-00-00", dat.version)
        assertEquals(5, dat.roms.size)
        assertEquals(2, dat.gameCount)
        assertEquals(DatRom("Atelier Marie (Japan)", "Atelier Marie (Japan) (Track 1).bin", 356894832, "f556d1b3", "aaaa"), dat.roms[0])
    }

    @Test
    fun readsDatInsideZip() {
        val zip = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use {
                it.putNextEntry(ZipEntry("readme.txt")); it.write("hi".toByteArray())
                it.putNextEntry(ZipEntry("Sony - PlayStation (2026).dat")); it.write(xml.toByteArray())
            }
        }.toByteArray()
        assertEquals("Sony - PlayStation", DatParser.read(zip.inputStream()).single().name)
    }

    private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { z -> entries.forEach { (name, data) -> z.putNextEntry(ZipEntry(name)); z.write(data) } }
    }.toByteArray()

    @Test
    fun readsZipsInsideZip() {
        val ps2 = xml.replace("Sony - PlayStation<", "Sony - PlayStation 2<")
        val bundle = zip(
            "psx.zip" to zip("Sony - PlayStation.dat" to xml.toByteArray()),
            "notes.txt" to "x".toByteArray(),
            "ps2.zip" to zip("Sony - PlayStation 2.dat" to ps2.toByteArray()),
        )
        val names = mutableListOf<String>()
        DatParser.read(bundle.inputStream()) { names += it.name }
        assertEquals(listOf("Sony - PlayStation", "Sony - PlayStation 2"), names)
    }

    @Test(expected = DatFormatException::class)
    fun rejectsZipWithoutDat() {
        DatParser.read(zip("readme.txt" to "hi".toByteArray()).inputStream())
    }

    @Test(expected = DatFormatException::class)
    fun rejectsNonDat() {
        DatParser.read("<html><body>not a dat</body></html>".byteInputStream())
    }

    @Test
    fun verifiedWhenAllTracksMatchOneGame() {
        // 2トラック目は別タイトルとも一致するが、両方そろうのは1タイトルだけ。CUEは数えない
        val match = index().match(listOf(file("a.bin", 356894832, "AAAA"), file("b.bin", 56734944, "bbbb")))
        assertEquals(RedumpMatch.Verified("Atelier Marie (Japan)", "Sony - PlayStation"), match)
    }

    @Test
    fun rejectsDuplicateAndSwappedTracks() {
        val a = file("a.bin", 356894832, "aaaa")
        val b = file("b.bin", 56734944, "bbbb")
        assertEquals(1, (index().match(listOf(a, a)) as RedumpMatch.Partial).matched)
        assertEquals(0, (index().match(listOf(b, a)) as RedumpMatch.Partial).matched)
        assertTrue(index().match(listOf(a, file("cue", 300, "cccc"))) !is RedumpMatch.Verified)
    }

    @Test
    fun repeatedAudioIsValidWhenListedTwice() {
        val silence = DatRom("album", "1.bin", 2352, "", "abcd")
        val index = RedumpIndex(listOf(Dat("cd", "", listOf(silence, silence.copy(name = "2.bin")))))
        val track = file("track", 2352, "abcd")
        val match = index.match(listOf(track, track)) as RedumpMatch.Verified
        assertEquals(listOf("1.bin", "2.bin"), index.trackNames(match))
    }

    @Test
    fun partialWhenATrackDiffers() {
        val match = index().match(listOf(file("a.bin", 356894832, "ffff"), file("b.bin", 56734944, "bbbb")))
        assertTrue(match is RedumpMatch.Partial)
        assertEquals(1, (match as RedumpMatch.Partial).matched)
    }

    @Test
    fun partialWhenTracksAreMissing() {
        val match = index().match(listOf(file("a.bin", 356894832, "aaaa")))
        assertTrue(match is RedumpMatch.Partial)
    }

    @Test
    fun notFoundAndSizeMismatch() {
        assertEquals(RedumpMatch.NotFound, index().match(listOf(file("x.iso", 1, "eeee"))))
        assertNull(index().lookup(file("a.bin", 123, "aaaa")))
    }

    @Test
    fun storeRoundTripAndReplace() {
        val store = DatStore(temp.newFolder("dats"))
        val dat = DatParser.read(xml.byteInputStream()).single()
        store.add(dat)
        store.add(dat.copy(version = "new"))
        val entries = store.list()
        assertEquals(1, entries.size)
        assertEquals("new", entries[0].version)
        assertEquals(2, entries[0].games)
        assertEquals(
            RedumpMatch.Verified("Atelier Marie (Japan)", "Sony - PlayStation"),
            store.loadIndex().match(listOf(file("a.bin", 356894832, "aaaa"), file("b.bin", 56734944, "bbbb"))),
        )
        store.clear()
        assertTrue(store.loadIndex().isEmpty)
    }
}
