package com.kira3.imageripping.rip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameIdTest {
    private fun ipBin(magic: String = "SEGA SEGASATURN ", code: String = "T-8109H  ") =
        ByteArray(2048).also {
            magic.toByteArray().copyInto(it, 0)
            code.padEnd(10).toByteArray().copyInto(it, 0x20)
        }

    @Test
    fun readsSaturnProductNumber() {
        assertEquals("T-8109H", GameId.parseSaturnHeader(ipBin()))
        assertEquals("GS-9001", GameId.parseSaturnHeader(ipBin(code = "GS-9001")))
    }

    @Test
    fun rejectsNonSaturnSector() {
        assertNull(GameId.parseSaturnHeader(ipBin(magic = "NOT A SATURN DSC")))
        assertNull(GameId.parseSaturnHeader(ByteArray(2048)))
    }

    @Test
    fun rejectsBlankProductNumber() {
        assertNull(GameId.parseSaturnHeader(ipBin(code = "")))
    }

    @Test
    fun detectsSaturnSector() {
        assertEquals(true, GameId.isSaturn(ipBin()))
        assertEquals(false, GameId.isSaturn(ByteArray(2048)))
    }
}

class DiscIdentifyTest {
    private fun sector(vararg fields: Pair<Int, String>) = ByteArray(2048).also { s ->
        fields.forEach { (offset, text) -> text.toByteArray().copyInto(s, offset) }
    }

    /** LBA → セクタの表。載っていないLBAは空のセクタ。 */
    private fun disc(sectors: Map<Int, ByteArray>): (Int) -> ByteArray = { sectors[it] ?: ByteArray(2048) }

    private fun pvd(systemId: String, volumeId: String, rootLba: Int = 20) = sector(1 to "CD001", 8 to systemId.padEnd(32), 40 to volumeId.padEnd(32)).also {
        it[0] = 1
        it[156] = 34 // ルートのディレクトリレコード長
        it[156 + 2] = rootLba.toByte()
        it[156 + 10] = 0; it[156 + 11] = 8 // サイズ 2048
        it[156 + 32] = 1
    }

    private fun directory(name: String, lba: Int, size: Int) = ByteArray(2048).also {
        val length = 33 + name.length
        it[0] = length.toByte()
        it[2] = lba.toByte()
        it[10] = (size and 0xFF).toByte(); it[11] = (size shr 8).toByte()
        it[32] = name.length.toByte()
        name.toByteArray().copyInto(it, 33)
    }

    @Test
    fun identifiesMegaCd() {
        val boot = sector(0 to "SEGADISCSYSTEM  ", 0x100 to "SEGA MEGA DRIVE ", 0x180 to "GM T-93035 -00")
        assertEquals(DiscId(DiscSystem.MEGA_CD, "T-93035"), GameId.identify(0, disc(mapOf(0 to boot))))
        assertEquals("G-6012", GameId.parseMegaCdHeader(sector(0 to "SEGADISCSYSTEM  ", 0x180 to "GM G-6012-00  ")))
    }

    @Test
    fun identifiesDreamcast() {
        val boot = sector(
            0 to "SEGA SEGAKATANA SEGA ENTERPRISES",
            0x40 to "HDR-0028  ",
            0x80 to "JLEAGUE PRO SOCCER CLUB MAKER",
        )
        assertEquals(DiscId(DiscSystem.DREAMCAST, "HDR-0028"), GameId.identify(0, disc(mapOf(0 to boot))))
        val titleOnly = sector(0 to "SEGA SEGAKATANA ", 0x80 to "MY DREAMCAST GAME")
        assertEquals(DiscId(DiscSystem.DREAMCAST, "MY DREAMCAST GAME"), GameId.identify(0, disc(mapOf(0 to titleOnly))))
    }

    @Test
    fun identifies3do() {
        val header = sector(0x28 to "CD-ROM").also { s ->
            s[0] = 1; s[6] = 1
            for (i in 1..5) s[i] = 0x5A
        }
        assertEquals(DiscId(DiscSystem.THREE_DO, "CD-ROM"), GameId.identify(0, disc(mapOf(0 to header))))
    }

    @Test
    fun identifiesPcEngineOnSecondTrack() {
        val copyright = sector(0x20 to "PC Engine CD-ROM SYSTEM\u0000Copyright HUDSON SOFT")
        assertEquals(DiscId(DiscSystem.PC_ENGINE, null), GameId.identify(3000, disc(mapOf(3001 to copyright))))
    }

    @Test
    fun identifiesPcFx() {
        assertEquals(DiscSystem.PC_FX, GameId.identify(0, disc(mapOf(0 to sector(0 to "PC-FX:Hu_CD-ROM ")))).system)
    }

    @Test
    fun identifiesCdi() {
        val label = sector(1 to "CD-I ", 40 to "MYGAME".padEnd(32)).also { it[0] = 1 }
        assertEquals(DiscId(DiscSystem.CD_I, "MYGAME"), GameId.identify(0, disc(mapOf(16 to label))))
    }

    @Test
    fun distinguishesPs1AndPs2BySystemCnf() {
        fun withCnf(text: String) = disc(mapOf(
            16 to pvd("PLAYSTATION", "VOLUME"),
            20 to directory("SYSTEM.CNF;1", 21, text.length),
            21 to sector(0 to text),
        ))
        assertEquals(DiscId(DiscSystem.PS1, "SLPS-01234"), GameId.identify(0, withCnf("BOOT = cdrom:\\SLPS_012.34;1\r\n")))
        assertEquals(DiscId(DiscSystem.PS2, "SLPM-65432"), GameId.identify(0, withCnf("BOOT2 = cdrom0:\\SLPM_654.32;1\r\n")))
    }

    @Test
    fun identifiesNeoGeoCdByIplTxt() {
        val sectors = disc(mapOf(16 to pvd("", "NEOGEO"), 20 to directory("IPL.TXT;1", 21, 100)))
        assertEquals(DiscId(DiscSystem.NEO_GEO_CD, "NEOGEO"), GameId.identify(0, sectors))
    }

    @Test
    fun unknownIsoUsesVolumeName() {
        assertEquals(DiscId(null, "PCGAME"), GameId.identify(0, disc(mapOf(16 to pvd("WIN32", "PCGAME")))))
    }
}
