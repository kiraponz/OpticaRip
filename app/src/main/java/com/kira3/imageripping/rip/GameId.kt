package com.kira3.imageripping.rip

import androidx.annotation.StringRes
import com.kira3.imageripping.R
import com.kira3.imageripping.scsi.IsoVolumeDescriptor
import com.kira3.imageripping.t

/** ディスクの機種。判定の目印は各機種のブートセクタやファイルシステム。 */
enum class DiscSystem(@StringRes private val labelRes: Int) {
    PS1(R.string.system_ps1),
    PS2(R.string.system_ps2),
    SATURN(R.string.system_saturn),
    DREAMCAST(R.string.system_dreamcast),
    MEGA_CD(R.string.system_mega_cd),
    PC_ENGINE(R.string.system_pc_engine),
    PC_FX(R.string.system_pc_fx),
    THREE_DO(R.string.system_3do),
    NEO_GEO_CD(R.string.system_neo_geo_cd),
    CD_I(R.string.system_cd_i);

    val label: String get() = t(labelRes)
}

/** 機種（分からなければ null）と、ファイル名に使う型番やボリューム名。 */
data class DiscId(val system: DiscSystem?, val name: String?)

/** ディスクからファイル名に使う名前を探す。 */
object GameId {
    private val PRODUCT_CODE = Regex("""([A-Z]{4})[_-](\d{3})\.?(\d{2})""")

    /**
     * 機種と型番（例: SLPS-01234、T-8109H）を調べる。型番がなければボリューム名。
     * ディレクトリ内のアドレスはディスク上の絶対LBA。
     * @param dataStart 最初のデータトラックの先頭LBA
     * @param readUserData LBA を受け取り、そのセクタのユーザーデータ2048バイトを返す
     */
    fun identify(dataStart: Int, readUserData: (Int) -> ByteArray): DiscId {
        val boot = readUserData(dataStart)
        parseSaturnHeader(boot)?.let { return DiscId(DiscSystem.SATURN, it) }
        if (isSaturn(boot)) return DiscId(DiscSystem.SATURN, null)
        if (isDreamcast(boot)) return DiscId(DiscSystem.DREAMCAST, parseDreamcastHeader(boot))
        if (isMegaCd(boot)) return DiscId(DiscSystem.MEGA_CD, parseMegaCdHeader(boot))
        if (is3do(boot)) return DiscId(DiscSystem.THREE_DO, parse3doLabel(boot))
        if (isPcFx(boot)) return DiscId(DiscSystem.PC_FX, null)
        // PCエンジンは ISO9660 ではなく、2セクタ目に著作権表示がある
        if (runCatching { isPcEngine(readUserData(dataStart + 1)) }.getOrDefault(false)) {
            return DiscId(DiscSystem.PC_ENGINE, null)
        }

        val pvdSector = readUserData(dataStart + 16)
        parseCdiLabel(pvdSector)?.let { return DiscId(DiscSystem.CD_I, it.ifBlank { null }) }
        val pvd = IsoVolumeDescriptor.parsePrimary(pvdSector) ?: return DiscId(null, null)
        val volume = pvd.volumeId.ifBlank { null }
        val isPlayStation = pvd.systemId == "PLAYSTATION"
        val root = DirectoryRecord.parse(pvdSector, 156)
            ?: return DiscId(if (isPlayStation) DiscSystem.PS1 else null, volume)
        // 初期のPS1にはシステムIDが PLAYSTATION でないものもあるので、SYSTEM.CNF があればPS系とみなす
        val systemCnf = findFile(root, "SYSTEM.CNF", readUserData)
            ?.let { readFile(it, readUserData) }
            ?.let { String(it, Charsets.US_ASCII) }
        val code = systemCnf?.let(::parseSystemCnf)
        if (isPlayStation || code != null) {
            val system = if (systemCnf != null && isPs2SystemCnf(systemCnf)) DiscSystem.PS2 else DiscSystem.PS1
            return DiscId(system, code ?: volume)
        }
        if (findFile(root, "IPL.TXT", readUserData) != null) return DiscId(DiscSystem.NEO_GEO_CD, volume)
        return DiscId(null, volume)
    }

    /** `BOOT = cdrom:\SLPS_012.34;1`（PS2は BOOT2 = cdrom0:\...）から型番を取り出す。 */
    fun parseSystemCnf(text: String): String? {
        val boot = text.lineSequence().firstOrNull { it.trimStart().startsWith("BOOT") } ?: return null
        val match = PRODUCT_CODE.find(boot.uppercase()) ?: return null
        val (prefix, a, b) = match.destructured
        return "$prefix-$a$b"
    }

    private fun isPs2SystemCnf(text: String) = text.lineSequence().any { it.trimStart().startsWith("BOOT2") }

    /** データトラック先頭セクタがセガサターンの IP.BIN かどうか。 */
    fun isSaturn(sector: ByteArray) = sector.startsWith("SEGA SEGASATURN ")

    /**
     * セガサターンの IP.BIN（データトラック先頭セクタ）から型番（例: T-8109H）を読む。
     * 先頭が `SEGA SEGASATURN ` で、型番は 0x20 からの10バイト（空白埋め）。
     */
    fun parseSaturnHeader(sector: ByteArray): String? {
        if (!isSaturn(sector)) return null
        return printable(sector, 0x20, 10)
    }

    /** データトラック先頭セクタがドリームキャストの IP.BIN かどうか。 */
    fun isDreamcast(sector: ByteArray) = sector.startsWith("SEGA SEGAKATANA ")

    /**
     * ドリームキャストの IP.BIN（LBA 0 または LBA 45000）から型番（0x40 からの10バイト、例: HDR-0028）を読む。
     * 型番がなければ 0x80 からのタイトル（128バイト）を返す。
     */
    fun parseDreamcastHeader(sector: ByteArray): String? {
        if (!isDreamcast(sector)) return null
        return printable(sector, 0x40, 10) ?: printable(sector, 0x80, 128)
    }

    /** メガCD（SEGA CD、32X CD を含む）のブートセクタ。先頭が `SEGADISCSYSTEM  `。 */
    fun isMegaCd(sector: ByteArray) = sector.startsWith("SEGADISCSYSTEM  ")

    /**
     * メガCDのブートセクタから型番（例: T-93035）を読む。
     * 0x100 からメガドライブのROMヘッダと同じ形式で、0x180 からの14バイトが `GM T-93035 -00` のような製品番号。
     * 先頭の種別（GM）と末尾の版数（-00）は除く。
     */
    fun parseMegaCdHeader(sector: ByteArray): String? {
        if (!isMegaCd(sector)) return null
        val serial = printable(sector, 0x180, 14) ?: return null
        val code = serial.removePrefix("GM").trim().replace(Regex("""\s*-\s*\d{2}$"""), "").trim()
        return code.ifEmpty { null }
    }

    /** 3DO（Opera ファイルシステム）のボリュームヘッダ。先頭が 01 5A 5A 5A 5A 5A 01。 */
    fun is3do(sector: ByteArray) =
        sector.size >= 0x48 && sector[0].toInt() == 1 && sector[6].toInt() == 1 &&
            (1..5).all { sector[it].toInt() == 0x5A }

    /** 3DO のボリューム名（0x28 からの32バイト）。型番はディスクにないので、これを名前に使う。 */
    fun parse3doLabel(sector: ByteArray): String? = if (is3do(sector)) printable(sector, 0x28, 32) else null

    /** PC-FX のデータトラック先頭セクタ。`PC-FX:Hu_CD-ROM` で始まる。 */
    fun isPcFx(sector: ByteArray) = sector.startsWith("PC-FX:Hu_CD-ROM")

    /** PCエンジン CD-ROM² のデータトラック2セクタ目。0x20 から `PC Engine CD-ROM SYSTEM` の著作権表示がある。 */
    fun isPcEngine(sector: ByteArray) =
        sector.size >= 0x20 + 23 && String(sector, 0x20, 23, Charsets.US_ASCII) == "PC Engine CD-ROM SYSTEM"

    /** CD-i（グリーンブック）のディスクラベル。ISO9660 と同じ位置に `CD-I ` があり、ボリューム名も同じ位置。 */
    fun parseCdiLabel(sector: ByteArray): String? {
        if (sector.size < 72 || sector[0].toInt() != 1 || String(sector, 1, 5, Charsets.US_ASCII) != "CD-I ") return null
        return String(sector, 40, 32, Charsets.US_ASCII).trim()
    }

    private fun ByteArray.startsWith(magic: String) =
        size >= magic.length && String(this, 0, magic.length, Charsets.US_ASCII) == magic

    /** 空白・NUL埋めの文字列を取り出す。印字できない文字が混じっていれば null。 */
    private fun printable(sector: ByteArray, offset: Int, length: Int): String? {
        if (sector.size < offset + length) return null
        val text = String(sector, offset, length, Charsets.US_ASCII).trim { it <= ' ' || it == '\u0000' }
        return text.takeIf { it.isNotEmpty() && it.all { c -> c in ' '..'~' } }
    }

    /** ファイル名に使えない文字を置き換える。 */
    fun sanitize(name: String) = name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()

    private fun findFile(
        dir: DirectoryRecord,
        name: String,
        readUserData: (Int) -> ByteArray,
    ): DirectoryRecord? {
        val sectors = (dir.size + 2047) / 2048
        for (i in 0 until minOf(sectors, 16)) {
            val sector = readUserData(dir.lba + i)
            var offset = 0
            while (offset < 2048) {
                val length = sector[offset].toInt() and 0xFF
                if (length == 0) break // このセクタの残りは空き
                val record = DirectoryRecord.parse(sector, offset)
                if (record != null && record.name.substringBefore(';').equals(name, ignoreCase = true)) {
                    return record
                }
                offset += length
            }
        }
        return null
    }

    private fun readFile(file: DirectoryRecord, readUserData: (Int) -> ByteArray): ByteArray? {
        if (file.size > 16 * 1024) return null
        val sectors = (file.size + 2047) / 2048
        val data = (0 until sectors).fold(ByteArray(0)) { acc, i -> acc + readUserData(file.lba + i) }
        return data.copyOf(file.size)
    }

    private data class DirectoryRecord(val lba: Int, val size: Int, val name: String) {
        companion object {
            fun parse(sector: ByteArray, offset: Int): DirectoryRecord? {
                if (offset + 33 > sector.size) return null
                val nameLength = sector[offset + 32].toInt() and 0xFF
                if (offset + 33 + nameLength > sector.size) return null
                return DirectoryRecord(
                    lba = sector.u32le(offset + 2),
                    size = sector.u32le(offset + 10),
                    name = String(sector, offset + 33, nameLength, Charsets.US_ASCII),
                )
            }

            private fun ByteArray.u32le(offset: Int) =
                (this[offset].toInt() and 0xFF) or
                    ((this[offset + 1].toInt() and 0xFF) shl 8) or
                    ((this[offset + 2].toInt() and 0xFF) shl 16) or
                    ((this[offset + 3].toInt() and 0xFF) shl 24)
        }
    }
}
