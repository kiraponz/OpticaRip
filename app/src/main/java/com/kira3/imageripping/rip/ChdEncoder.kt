package com.kira3.imageripping.rip

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** CUEの1トラック分。位置はファイルの先頭からのフレーム数（1フレーム = 1セクタ）。 */
data class CueTrack(
    val number: Int,
    /** "AUDIO"、"MODE1/2352" など。 */
    val type: String,
    val file: String,
    val index00: Int?,
    val index01: Int,
    /** PREGAP コマンドの長さ（ファイルには含まれない無音/無データ）。 */
    val pregap: Int,
    /** Redump Dreamcast CUE で `REM HIGH-DENSITY AREA` 以降に属するか。 */
    val highDensity: Boolean = false,
)

object CueParser {
    /** Redump 形式の Dreamcast マルチ CUE かどうか（MAME の `is_gdicue` と同じ判定）。 */
    fun isGdRomCue(cue: String): Boolean {
        var hasSingle = false
        var hasHigh = false
        cue.removePrefix("\uFEFF").lineSequence().forEach { line ->
            val trimmed = line.trim().uppercase()
            if (trimmed == "REM SINGLE-DENSITY AREA") hasSingle = true
            if (trimmed == "REM HIGH-DENSITY AREA") hasHigh = true
        }
        return hasSingle && hasHigh
    }

    fun parse(cue: String): List<CueTrack> {
        val tracks = mutableListOf<CueTrack>()
        var file: String? = null
        var number = 0
        var type = ""
        var index00: Int? = null
        var index01: Int? = null
        var pregap = 0
        var highDensity = false
        var inTrack = false

        fun close() {
            if (!inTrack) return
            tracks += CueTrack(
                number, type, file ?: throw RipException(t(R.string.err_cue_no_file, number)),
                index00, index01 ?: throw RipException(t(R.string.err_cue_no_index, number)), pregap, highDensity,
            )
        }

        cue.removePrefix("\uFEFF").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val upper = line.uppercase()
            if (upper == "REM SINGLE-DENSITY AREA") {
                close(); inTrack = false
                highDensity = false
                return@forEach
            }
            if (upper == "REM HIGH-DENSITY AREA") {
                close(); inTrack = false
                highDensity = true
                return@forEach
            }
            val words = tokens(line)
            when (words.first().uppercase()) {
                "FILE" -> {
                    close(); inTrack = false
                    file = words.getOrNull(1)
                }
                "TRACK" -> {
                    close()
                    inTrack = true
                    number = words.getOrNull(1)?.toIntOrNull() ?: throw RipException(t(R.string.err_cue_track_line, line))
                    type = words.getOrNull(2)?.uppercase() ?: ""
                    index00 = null; index01 = null; pregap = 0
                }
                "INDEX" -> if (inTrack) {
                    val position = msf(words.getOrNull(2), line)
                    when (words.getOrNull(1)?.toIntOrNull()) {
                        0 -> index00 = position
                        1 -> index01 = position
                    }
                }
                "PREGAP" -> if (inTrack) pregap = msf(words.getOrNull(1), line)
            }
        }
        close()
        if (tracks.isEmpty()) throw RipException(t(R.string.err_cue_no_tracks))
        return tracks
    }

    private fun msf(text: String?, line: String): Int {
        val parts = text?.split(':')?.map { it.toIntOrNull() }
        if (parts == null || parts.size != 3 || parts.any { it == null }) throw RipException(t(R.string.err_cue_time, line))
        return (parts[0]!! * 60 + parts[1]!!) * 75 + parts[2]!!
    }

    /** 空白区切り。"" で囲まれた部分は1語にする。 */
    private fun tokens(line: String): List<String> =
        Regex("\"([^\"]*)\"|(\\S+)").findAll(line).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
}

/** CHDに入れる1トラック。 */
data class CdTrackPlan(
    val number: Int,
    val cueType: String,
    val file: String,
    /** ファイル内でこのトラックが始まるフレーム（INDEX 00 があればそこ）。 */
    val startFrame: Int,
    /** CHDに入れるフレーム数（ファイルに含まれるプリギャップおよび GD-ROM の PAD を含む）。 */
    val frames: Int,
    val pregap: Int,
    /** プリギャップのデータがファイルに含まれているか。PREGAPコマンドや GDI の仮想プリギャップは含まれない。 */
    val pregapStored: Boolean,
    /** Dreamcast GD-ROM の `CHGD` メタデータを使うか。 */
    val isGdRom: Boolean = false,
    /** GD-ROM の Single-Density 領域末尾に挿入するゼロパディングフレーム数（LBA 45000 揃え用）。 */
    val padFrames: Int = 0,
) {
    val isAudio get() = cueType == "AUDIO"
    /** ファイルから実際に読み出すフレーム数。 */
    val fileFrames get() = frames - padFrames
    val chdType get() = when (cueType) {
        "AUDIO" -> "AUDIO"
        "MODE1/2352" -> "MODE1_RAW"
        else -> "MODE2_RAW"
    }

    /** CHDの中では、各トラックを4フレームの倍数に揃えて置く（足りない分は0）。 */
    val paddedFrames get() = (frames + 3) / 4 * 4

    fun metadata() = if (isGdRom) {
        ChdMetadata(
            "CHGD",
            ("TRACK:$number TYPE:$chdType SUBTYPE:NONE FRAMES:$frames PAD:$padFrames PREGAP:$pregap " +
                "PGTYPE:${if (pregapStored) "V" else ""}$chdType PGSUB:NONE POSTGAP:0\u0000").toByteArray(Charsets.US_ASCII),
        )
    } else {
        ChdMetadata(
            "CHT2",
            ("TRACK:$number TYPE:$chdType SUBTYPE:NONE FRAMES:$frames PREGAP:$pregap " +
                "PGTYPE:${if (pregapStored) "V" else ""}$chdType PGSUB:NONE POSTGAP:0\u0000").toByteArray(Charsets.US_ASCII),
        )
    }
}

object ChdEncoder {
    const val CD_FRAME = CdZlibCodec.FRAME
    const val CD_FRAMES_PER_HUNK = 8
    const val DVD_SECTOR = 2048
    const val GDROM_HD_START = 45_000
    private const val DVD_HUNK = DVD_SECTOR * 8
    private const val RAW_SECTOR = CdZlibCodec.MAIN

    /**
     * CUEのトラックを、CHDに入れる形に直す。
     * [isGdRom] が true のとき、MAME `adjust_high_density_area` と同様に
     * Single-Density 最終トラックへ LBA 45000 までの PAD を付加し `CHGD` メタデータを使う。
     * @param fileFrames ファイル名から、そのファイルのフレーム数（2352バイト単位）を返す
     */
    fun plan(tracks: List<CueTrack>, isGdRom: Boolean = false, fileFrames: (String) -> Int): List<CdTrackPlan> {
        val base = tracks.mapIndexed { i, track ->
            if (track.type != "AUDIO" && track.type != "MODE1/2352" && track.type != "MODE2/2352") {
                throw RipException(t(R.string.err_unsupported_track, track.number, track.type))
            }
            val size = fileFrames(track.file)
            val start = track.index00 ?: track.index01
            val next = tracks.getOrNull(i + 1)?.takeIf { it.file == track.file }
            val end = next?.let { it.index00 ?: it.index01 } ?: size
            if (end <= start || end > size) throw RipException(t(R.string.err_track_range, track.number, track.file))
            val stored = track.index00 != null
            CdTrackPlan(
                number = track.number,
                cueType = track.type,
                file = track.file,
                startFrame = start,
                frames = end - start,
                pregap = if (stored) track.index01 - track.index00 else track.pregap,
                pregapStored = stored,
                isGdRom = isGdRom,
            )
        }.toMutableList()

        if (isGdRom) {
            var physOfs = 0
            for (i in 1 until base.size) {
                val prev = base[i - 1]
                if (tracks[i].highDensity && !tracks[i - 1].highDensity) {
                    val dif = GDROM_HD_START - (physOfs + prev.frames)
                    if (dif < 0) throw RipException(t(R.string.err_gdi_invalid))
                    base[i - 1] = prev.copy(frames = prev.frames + dif, padFrames = dif)
                    physOfs = GDROM_HD_START
                } else {
                    physOfs += prev.frames
                }
            }
        }
        return base
    }

    /**
     * GDI のトラック一覧を、MAME `parse_gdi` と同じ規則で `CHGD` 用の CHD プランに変換する。
     */
    fun planGdi(entries: List<GdiEntry>, fileFrames: (String) -> Int): List<CdTrackPlan> {
        if (entries.size < 3) throw RipException(t(R.string.err_gdi_invalid))
        val plans = mutableListOf<CdTrackPlan>()
        var prevPhysOfs = 0
        entries.forEachIndexed { i, entry ->
            if (entry.sectorSize != RAW_SECTOR) throw RipException(t(R.string.err_gdi_sector_size))
            val count = fileFrames(entry.fileName)
            if (count <= 0) throw RipException(t(R.string.err_track_range, entry.number, entry.fileName))
            val cueType = if ((entry.control and 4) != 0) "MODE1/2352" else "AUDIO"
            var pregap = 0
            var physOfs = entry.startLba

            if (i > 0) {
                val prev = plans[i - 1]
                val dif = physOfs - (prevPhysOfs + prev.frames)
                if (dif < 0) throw RipException(t(R.string.err_gdi_invalid))
                if (physOfs == GDROM_HD_START) {
                    plans[i - 1] = prev.copy(frames = prev.frames + dif, padFrames = dif)
                } else {
                    pregap = dif
                    physOfs -= dif
                }
            }
            plans += CdTrackPlan(
                number = entry.number,
                cueType = cueType,
                file = entry.fileName,
                startFrame = 0,
                frames = count,
                pregap = pregap,
                pregapStored = false,
                isGdRom = true,
                padFrames = 0,
            )
            prevPhysOfs = physOfs
        }
        return plans
    }

    /**
     * CDをCHD（cdzl）にして [out] へ書く。
     * 音声トラックは、CHDの決まりに合わせてサンプルのバイト順を入れ替える（BINはリトルエンディアン、CHDはビッグエンディアン）。
     * @param open ファイル名から入力ストリームを開く
     * @param onBytes 読んだバイト数の通知
     * @param check 呼ぶたびに中止されていないか確かめる（中止なら例外を投げる）
     * @param stats ECCを省いたフレーム数などを受け取る
     */
    fun encodeCd(
        plan: List<CdTrackPlan>,
        open: (String) -> InputStream,
        temp: File,
        out: OutputStream,
        onBytes: (Int) -> Unit = {},
        check: () -> Unit = {},
        stats: CdStats = CdStats(),
        onSize: (Long) -> Unit = {},
    ) {
        ChdWriter(temp, CD_FRAME * CD_FRAMES_PER_HUNK, CD_FRAME, CdZlibCodec(CD_FRAMES_PER_HUNK, stats)).use { writer ->
            val chunk = 64
            val raw = ByteArray(chunk * RAW_SECTOR)
            val frames = ByteArray(chunk * CD_FRAME) // サブコードの部分は0のまま
            val padding = ByteArray(CD_FRAME)
            for (track in plan) {
                open(track.file).use { input ->
                    skipFully(input, track.startFrame.toLong() * RAW_SECTOR, track.file)
                    var left = track.fileFrames
                    while (left > 0) {
                        check()
                        val n = minOf(left, chunk)
                        readFully(input, raw, n * RAW_SECTOR, track.file)
                        if (track.isAudio) swapPairs(raw, n * RAW_SECTOR)
                        for (k in 0 until n) System.arraycopy(raw, k * RAW_SECTOR, frames, k * CD_FRAME, RAW_SECTOR)
                        writer.write(frames, 0, n * CD_FRAME)
                        onBytes(n * RAW_SECTOR)
                        left -= n
                    }
                }
                // GD-ROM の PAD フレーム + 4フレーム境界のパディングをゼロで埋める
                var padLeft = track.padFrames + (track.paddedFrames - track.frames)
                val zeroChunk = ByteArray(minOf(chunk, maxOf(1, padLeft)) * CD_FRAME)
                while (padLeft > 0) {
                    check()
                    val n = minOf(padLeft, chunk)
                    writer.write(zeroChunk, 0, n * CD_FRAME)
                    padLeft -= n
                }
            }
            writer.finish(plan.map { it.metadata() }, out, onSize)
        }
    }

    /** 2048バイト/セクタのISOをCHD（zlib）にして [out] へ書く。 */
    fun encodeDvd(
        input: InputStream,
        size: Long,
        temp: File,
        out: OutputStream,
        onBytes: (Int) -> Unit = {},
        check: () -> Unit = {},
        onSize: (Long) -> Unit = {},
    ) {
        if (size <= 0 || size % DVD_SECTOR != 0L) throw RipException(t(R.string.err_iso_size))
        ChdWriter(temp, DVD_HUNK, DVD_SECTOR, ZlibCodec()).use { writer ->
            val buffer = ByteArray(1 shl 20)
            var left = size
            while (left > 0) {
                check()
                val n = minOf(left, buffer.size.toLong()).toInt()
                readFully(input, buffer, n, "ISO")
                writer.write(buffer, 0, n)
                onBytes(n)
                left -= n
            }
            writer.finish(listOf(ChdMetadata("DVD ", byteArrayOf(0))), out, onSize)
        }
    }

    private fun swapPairs(data: ByteArray, length: Int) {
        var i = 0
        while (i + 1 < length) {
            val t = data[i]
            data[i] = data[i + 1]
            data[i + 1] = t
            i += 2
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray, length: Int, name: String) {
        var done = 0
        while (done < length) {
            val n = input.read(buffer, done, length - done)
            if (n < 0) throw EOFException(t(R.string.err_eof, name))
            done += n
        }
    }

    private fun skipFully(input: InputStream, bytes: Long, name: String) {
        var left = bytes
        val scratch = ByteArray(1 shl 16)
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped > 0) {
                left -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
                if (n < 0) throw EOFException(t(R.string.err_eof, name))
                left -= n
            }
        }
    }
}
