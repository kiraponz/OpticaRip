package com.kira3.imageripping.rip

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** DATに載っている1ファイル分の情報。 */
data class DatRom(val game: String, val name: String, val size: Long, val crc: String, val sha1: String)

/** 1機種分のDAT（Logiqx XML 形式。Redumpのダウンロードページで配布されているもの）。 */
data class Dat(val name: String, val version: String, val roms: List<DatRom>) {
    val gameCount get() = roms.distinctBy { it.game }.size
}

class DatFormatException(message: String) : IOException(message)

object DatParser {
    /** XML の DAT か、それを含む ZIP を読む。ZIP に複数入っていればすべて返す。 */
    fun read(input: InputStream): List<Dat> = mutableListOf<Dat>().also { dats -> read(input) { dats += it } }

    /**
     * XML の DAT か、それを含む ZIP を読み、1機種分読むごとに [onDat] を呼ぶ（全機種分をメモリに溜めない）。
     * ZIP の中の ZIP（機種ごとのZIPをまとめたもの）も読む。
     */
    fun read(input: InputStream, onDat: (Dat) -> Unit) {
        if (readEntries(input, onDat, depth = 0) == 0) throw DatFormatException(t(R.string.err_zip_no_dat))
    }

    /** 読んだDATの数を返す。 */
    private fun readEntries(input: InputStream, onDat: (Dat) -> Unit, depth: Int): Int {
        val buffered = BufferedInputStream(input)
        buffered.mark(4)
        val magic = ByteArray(2).also { buffered.read(it) }
        buffered.reset()
        if (magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
            onDat(parse(buffered))
            return 1
        }
        var count = 0
        // 閉じると外側のZIPの続きが読めなくなるので、閉じない入力にくるむ
        val zip = ZipInputStream(object : FilterInputStream(buffered) { override fun close() {} })
        generateSequence { zip.nextEntry }.filter { !it.isDirectory }.forEach { entry ->
            val name = entry.name.lowercase(Locale.ROOT)
            val entryInput = object : FilterInputStream(zip) { override fun close() {} }
            when {
                name.endsWith(".dat") || name.endsWith(".xml") -> { onDat(parse(entryInput)); count++ }
                name.endsWith(".zip") && depth < MAX_ZIP_DEPTH -> count += readEntries(entryInput, onDat, depth + 1)
            }
        }
        return count
    }

    private const val MAX_ZIP_DEPTH = 2

    fun parse(input: InputStream): Dat {
        val handler = Handler()
        try {
            SAXParserFactory.newInstance().newSAXParser().parse(input, handler)
        } catch (e: org.xml.sax.SAXException) {
            throw DatFormatException(t(R.string.err_dat_unreadable, e.message))
        }
        if (handler.roms.isEmpty()) throw DatFormatException(t(R.string.err_dat_empty))
        return Dat(handler.headerName.ifBlank { t(R.string.dat_unknown_name) }, handler.headerVersion, handler.roms)
    }

    private class Handler : DefaultHandler() {
        val roms = mutableListOf<DatRom>()
        var headerName = ""
        var headerVersion = ""
        private var inHeader = false
        private var game: String? = null
        private val text = StringBuilder()

        // DOCTYPE の外部DTDを取りに行かない（オフラインでも読めるように。外部実体の読み込みも防ぐ）
        override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            text.setLength(0)
            when (qName) {
                "header" -> inHeader = true
                "game", "machine" -> game = attributes.getValue("name")
                "rom" -> {
                    val gameName = game ?: return
                    val sha1 = attributes.getValue("sha1") ?: return
                    roms += DatRom(
                        game = gameName,
                        name = attributes.getValue("name") ?: "",
                        size = attributes.getValue("size")?.toLongOrNull() ?: -1,
                        crc = attributes.getValue("crc")?.lowercase(Locale.ROOT) ?: "",
                        sha1 = sha1.lowercase(Locale.ROOT),
                    )
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.appendRange(ch, start, start + length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            when (qName) {
                "header" -> inHeader = false
                "game", "machine" -> game = null
                "name" -> if (inHeader) headerName = text.toString().trim()
                "version" -> if (inHeader) headerVersion = text.toString().trim()
            }
        }
    }
}

/**
 * 読み込んだDATをアプリ内に保存する。DAT本体は再配布しないので、ユーザーが自分で用意したものだけを扱う。
 * 照合に要る項目だけをタブ区切りで保存し、同じ機種のDATを読み込んだら置き換える。
 */
class DatStore(private val dir: File) {

    data class Entry(val name: String, val version: String, val games: Int, val file: File)

    fun add(dat: Dat): Entry {
        dir.mkdirs()
        val file = File(dir, GameId.sanitize(dat.name).ifBlank { "dat" } + SUFFIX)
        val temp = File(dir, file.name + ".tmp")
        temp.bufferedWriter().use { w ->
            w.write("$HEADER_MARK\t${clean(dat.name)}\t${clean(dat.version)}\n")
            dat.roms.forEach { w.write("${clean(it.game)}\t${clean(it.name)}\t${it.size}\t${it.crc}\t${it.sha1}\n") }
        }
        if (!temp.renameTo(file)) {
            temp.delete()
            throw IOException(t(R.string.err_dat_save))
        }
        return Entry(dat.name, dat.version, dat.gameCount, file)
    }

    fun list(): List<Entry> = files().mapNotNull { file ->
        runCatching { load(file) }.getOrNull()?.let { Entry(it.name, it.version, it.gameCount, file) }
    }.sortedBy { it.name }

    /** 保存済みのDATをすべて読み、照合用の索引を作る。 */
    fun loadIndex(): RedumpIndex = RedumpIndex(files().mapNotNull { runCatching { load(it) }.getOrNull() })

    fun clear() {
        files().forEach { it.delete() }
    }

    private fun files() = dir.listFiles { f -> f.name.endsWith(SUFFIX) }?.toList() ?: emptyList()

    private fun load(file: File): Dat {
        var name = file.name.removeSuffix(SUFFIX)
        var version = ""
        val roms = mutableListOf<DatRom>()
        file.forEachLine { line ->
            val f = line.split('\t')
            when {
                f[0] == HEADER_MARK && f.size >= 3 -> { name = f[1]; version = f[2] }
                f.size == 5 -> roms += DatRom(f[0], f[1], f[2].toLongOrNull() ?: -1, f[3], f[4])
            }
        }
        return Dat(name, version, roms)
    }

    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    companion object {
        fun forApp(context: android.content.Context) = DatStore(File(context.filesDir, "dats"))

        private const val SUFFIX = ".tsv"
        private const val HEADER_MARK = "#dat"
    }
}

/** 吸い出したファイルとDATの照合結果。 */
sealed class RedumpMatch {
    /** すべてのファイルが同じタイトルのファイルと一致し、過不足もない。 */
    data class Verified(val game: String, val dat: String) : RedumpMatch()

    /** 一部のファイルだけ一致した（トラックの読み違いや、DATと構成が違うなど）。 */
    data class Partial(val games: List<String>, val matched: Int, val total: Int) : RedumpMatch()

    /** どのファイルもDATに載っていない（未登録のディスクか、吸い出しの誤り）。 */
    data object NotFound : RedumpMatch()
}

/** Dreamcast GD-ROM の Redump 変換に使う1タイトル分の DAT 情報。 */
data class DreamcastDatEntry(
    val dat: String,
    val game: String,
    val tracks: List<DatRom>,
    val cue: DatRom?,
)

class RedumpIndex(val dats: List<Dat>) {
    private data class Located(val rom: DatRom, val dat: String)

    private val bySha1: Map<String, List<Located>> =
        dats.flatMap { dat -> dat.roms.map { Located(it, dat.name) } }.groupBy { it.rom.sha1 }

    // DATの記載順を保持する。同じ無音トラックが複数回登場する場合もそれぞれ1件と数える。
    private val tracks = dats.asSequence().flatMap { dat ->
        dat.roms.asSequence().filter { it.isImage }.map { (dat.name to it.game) to it }
    }.groupBy({ it.first }, { it.second })

    private val cues = dats.asSequence().flatMap { dat ->
        dat.roms.asSequence().filter { !it.isImage }.map { (dat.name to it.game) to it }
    }.associate { it }

    fun trackNames(match: RedumpMatch.Verified) =
        tracks.getValue(match.dat to match.game).map { it.name }

    /** Track 1 の SHA-1 と総トラック数から Dreamcast DAT エントリ候補を探す。 */
    fun findDreamcastEntries(track1Sha1: String, trackCount: Int): List<DreamcastDatEntry> =
        tracks.entries.mapNotNull { (key, roms) ->
            if (roms.size == trackCount && roms.firstOrNull()?.sha1.equals(track1Sha1, ignoreCase = true)) {
                DreamcastDatEntry(key.first, key.second, roms, cues[key])
            } else {
                null
            }
        }

    val isEmpty get() = dats.isEmpty()

    /** [files] の各ファイルに一致するDATのファイル（なければ null）。 */
    fun lookup(file: FileHashes): DatRom? =
        bySha1[file.sha1.lowercase(Locale.ROOT)]?.firstOrNull { it.rom.size == file.size || it.rom.size < 0 }?.rom

    fun match(files: List<FileHashes>): RedumpMatch {
        if (files.isEmpty()) return RedumpMatch.NotFound
        // ファイルごとに、一致したタイトルの集合を求める（無音トラックなどは複数タイトルに一致しうる）
        val perFile = files.map { file ->
            bySha1[file.sha1.lowercase(Locale.ROOT)].orEmpty()
                .filter { it.rom.isImage && (it.rom.size == file.size || it.rom.size < 0) }
                .map { it.dat to it.rom.game }
                .toSet()
        }
        val candidates = perFile.flatten().toSet()
        if (candidates.isEmpty()) return RedumpMatch.NotFound
        // タイトルごとに同じ位置を1回ずつ照合する。別タイトルの一致数を合算しない。
        val scores = candidates.map { key ->
            val expected = tracks.getValue(key)
            val matched = files.indices.count { i ->
                val rom = expected.getOrNull(i) ?: return@count false
                rom.sha1.equals(files[i].sha1, ignoreCase = true) &&
                    (rom.size < 0 || rom.size == files[i].size)
            }
            if (expected.size == files.size && matched == files.size) {
                return RedumpMatch.Verified(key.second, key.first)
            }
            key.second to matched
        }
        val best = scores.maxOf { it.second }
        val games = scores.filter { it.second == best }.map { it.first }.distinct()
        return RedumpMatch.Partial(games.take(3), best, files.size)
    }

    /** 照合してファイルごとの結果と総合の結果を [say] で出し、総合の結果を返す。 */
    fun report(files: List<FileHashes>, say: (String) -> Unit): RedumpMatch {
        say(t(R.string.log_redump_header, dats.joinToString { it.name }))
        val match = match(files)
        val names = (match as? RedumpMatch.Verified)?.let(::trackNames)
        files.forEachIndexed { i, file ->
            val name = names?.get(i) ?: lookup(file)?.name
            say(if (name != null) t(R.string.log_dat_hit, file.fileName, name) else t(R.string.log_dat_miss, file.fileName))
        }
        when (match) {
            is RedumpMatch.Verified -> say(t(R.string.log_match, match.game))
            is RedumpMatch.Partial -> say(t(R.string.log_partial_match, match.matched, match.total, match.games.joinToString(" / ")))
            RedumpMatch.NotFound -> say(t(R.string.log_no_disc_match))
        }
        return match
    }

    private val DatRom.isImage get() = !name.lowercase(Locale.ROOT).endsWith(".cue")
}
