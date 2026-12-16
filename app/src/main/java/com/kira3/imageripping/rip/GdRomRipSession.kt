package com.kira3.imageripping.rip

import com.kira3.imageripping.R
import com.kira3.imageripping.drive.GdRomDriver
import com.kira3.imageripping.drive.GdTrackInfo
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32

/** Dreamcast GD-ROM の Redump 変換・GDI 出力ユーティリティ。 */
object DreamcastRedump {
    private const val SECTOR_SIZE = RawSector.SIZE

    private val EDC_TABLE = IntArray(256) { i ->
        var edc = i
        repeat(8) {
            edc = (edc ushr 1) xor if ((edc and 1) != 0) 0xD8018001.toInt() else 0
        }
        edc
    }

    fun calcEdc(sector: ByteArray): Int {
        var edc = 0
        for (i in 0 until 2064) {
            edc = (edc ushr 8) xor EDC_TABLE[(edc xor (sector[i].toInt() and 0xFF)) and 0xFF]
        }
        return edc
    }

    /** 有効な空の ECMA-130 Mode 1 セクタ（Sync + Header + 2048B ゼロ + EDC + 8B ゼロ + P/Q ECC）を生成する。 */
    fun blankMode1(lba: Int): ByteArray {
        val raw = ByteArray(SECTOR_SIZE)
        val frame = lba + 150
        val m = frame / 4500
        val rem = frame % 4500
        val s = rem / 75
        val f = rem % 75
        raw[12] = (((m / 10) shl 4) or (m % 10)).toByte()
        raw[13] = (((s / 10) shl 4) or (s % 10)).toByte()
        raw[14] = (((f / 10) shl 4) or (f % 10)).toByte()
        raw[15] = 0x01
        // Sync を先に入れてから EDC を計算し、最後に P/Q ECC を復元する
        CdEcc.restore(raw, 0)
        val edc = calcEdc(raw)
        raw[2064] = edc.toByte()
        raw[2065] = (edc ushr 8).toByte()
        raw[2066] = (edc ushr 16).toByte()
        raw[2067] = (edc ushr 24).toByte()
        CdEcc.restore(raw, 0)
        return raw
    }

    /**
     * GDI のトラック配置と DAT のトラックサイズから、各トラックの INDEX 00 プリギャップ長（セクタ数）を求める。
     * 整合しない場合は null。
     */
    fun computeGaps(tracks: List<GdTrackInfo>, entry: DreamcastDatEntry): IntArray? {
        if (tracks.size < 3 || entry.tracks.size != tracks.size) return null
        val gaps = IntArray(tracks.size)
        val areas = listOf(0 until 2, 2 until tracks.size)
        for (range in areas) {
            var pos = tracks[range.first].startLba
            for (i in range) {
                val size = entry.tracks[i].size
                if (size <= 0 || size % SECTOR_SIZE != 0L) return null
                val length = (size / SECTOR_SIZE).toInt()
                val gap = tracks[i].startLba - pos
                if (gap < 0 || gap >= length) return null
                gaps[i] = gap
                pos += length
            }
            val last = tracks[range.last]
            if (pos != last.endLba + 1) return null
        }
        return gaps
    }

    /** Dreamcast Redump 形式の CUE シート（CRLF）を生成する。 */
    fun buildCue(tracks: List<GdTrackInfo>, gaps: IntArray, trackFileNames: List<String>): String {
        val lines = mutableListOf<String>()
        tracks.forEachIndexed { i, t ->
            if (t.number == 1) lines += "REM SINGLE-DENSITY AREA"
            if (t.number == 3) lines += "REM HIGH-DENSITY AREA"
            lines += "FILE \"${trackFileNames[i]}\" BINARY"
            lines += "  TRACK %02d %s".format(t.number, if (t.isData) "MODE1/2352" else "AUDIO")
            val gap = gaps[i]
            if (gap > 0) lines += "    INDEX 00 00:00:00"
            lines += "    INDEX 01 %02d:%02d:%02d".format(gap / 4500, (gap / 75) % 60, gap % 75)
        }
        return lines.joinToString("\r\n", postfix = "\r\n")
    }

    /**
     * ステレオサンプル単位（4バイト）で音声トラックをずらし、DAT のサイズ・CRC32・SHA-1 と完全一致するオフセットを探す。
     */
    fun alignAudio(
        raw: ByteArray,
        item: DatRom,
        gapSectors: Int,
        maxSamples: Int = 588,
        hint: Int = 0,
    ): Pair<ByteArray, Int>? {
        val size = item.size.toInt()
        if (item.size <= 0 || item.size > Int.MAX_VALUE) return null
        val pad = maxSamples * 4
        val prefixZeros = gapSectors * SECTOR_SIZE + pad
        val suffixZeros = maxOf(0, size + pad - raw.size)
        val totalLen = prefixZeros + raw.size + suffixZeros
        val buf = ByteArray(totalLen)
        raw.copyInto(buf, prefixZeros)

        val expectedCrc = item.crc.takeIf { it.isNotEmpty() }?.toLongOrNull(16)
        val offsets = LinkedHashSet<Int>(maxSamples * 2 + 3)
        offsets += 0
        if (hint in -maxSamples..maxSamples) offsets += hint
        if (-hint in -maxSamples..maxSamples) offsets += -hint
        for (i in 1..maxSamples) {
            offsets += i
            offsets += -i
        }

        val crc = CRC32()
        for (shift in offsets) {
            val left = pad - shift * 4
            if (left < 0 || left + size > buf.size) continue
            if (expectedCrc != null) {
                crc.reset()
                crc.update(buf, left, size)
                if (crc.value != expectedCrc) continue
            }
            val sha1 = sha1Hex(buf, left, size)
            if (sha1.equals(item.sha1, ignoreCase = true)) {
                return buf.copyOfRange(left, left + size) to shift
            }
        }
        return null
    }

    fun hashFile(file: File, fileName: String): FileHashes {
        val hasher = Hasher()
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                hasher.update(buf, 0, n)
            }
        }
        return hasher.finish(fileName)
    }

    private fun sha1Hex(data: ByteArray, offset: Int, length: Int): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(data, offset, length)
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Dreamcast GD-ROM の吸い出しセッション。
 * 一時領域で全トラック（LD + HD）を吸い出し、DAT 一致時は Redump BIN/CUE へ変換、
 * 未登録・不一致時は GDI 形式へフォールバックして [output] へ保存する。
 */
class GdRomRipSession(
    private val driver: GdRomDriver,
    private val output: OutputTarget,
    private val tempDir: File,
    private val detectedName: String,
    private val log: (String) -> Unit,
    private val onProgress: (RipProgress) -> Unit,
    private val confirmOverwrite: suspend (conflicts: List<String>, stage: ConflictStage) -> OverwriteChoice,
    private val redump: RedumpIndex? = null,
    private val useRedumpNames: Boolean = false,
) {
    private val logText = StringBuilder()
    private var lastReport = 0L

    private fun say(line: String) {
        logText.append(line).append('\n')
        log(line)
    }

    suspend fun run(): RipResult {
        if (tempDir.usableSpace < MIN_TEMP_SPACE_BYTES) {
            throw RipException(t(R.string.err_gdrom_no_space, tempDir.usableSpace / (1024 * 1024)))
        }
        val workDir = File(tempDir, "gdrom-${UUID.randomUUID()}")
        workDir.mkdirs()
        val startedAt = System.nanoTime()
        try {
            say(t(R.string.log_gdrom_start, driver.displayName))
            val outcome = driver.ripFullDisc(workDir, ::say) { label, done, total ->
                report(label, done, total, RawSector.SIZE, startedAt)
            }

            // DAT が登録されており外周欠損がなければ Redump BIN/CUE 変換を試みる
            val track1File = File(workDir, outcome.tracks.first().gdiFileName)
            val track1Hash = DreamcastRedump.hashFile(track1File, track1File.name)
            val candidates = if (outcome.missingOuterSectors.isEmpty()) {
                redump?.findDreamcastEntries(track1Hash.sha1, outcome.tracks.size).orEmpty()
            } else {
                emptyList()
            }

            if (candidates.isNotEmpty()) {
                val converted = tryConvertRedump(workDir, outcome.tracks, candidates)
                if (converted != null) {
                    return writeRedumpOutput(converted, startedAt)
                }
                say(t(R.string.log_gdrom_fallback_gdi))
            } else if (redump != null && !redump.isEmpty) {
                say(t(R.string.log_gdrom_no_dat_entry))
            }

            return writeGdiOutput(workDir, outcome.tracks, outcome.missingOuterSectors, startedAt)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private data class ConvertedRedump(
        val entry: DreamcastDatEntry,
        val tracks: List<GdTrackInfo>,
        val gaps: IntArray,
        val stageFiles: List<File>,
    )

    private suspend fun tryConvertRedump(
        workDir: File,
        tracks: List<GdTrackInfo>,
        candidates: List<DreamcastDatEntry>,
    ): ConvertedRedump? {
        for (entry in candidates) {
            val gaps = DreamcastRedump.computeGaps(tracks, entry) ?: continue
            val stageDir = File(workDir, "redump-${UUID.randomUUID()}")
            stageDir.mkdirs()
            say(t(R.string.log_gdrom_converting_redump, entry.game))
            var hint = 0
            val stageFiles = mutableListOf<File>()
            var ok = true
            try {
                for (i in tracks.indices) {
                    currentCoroutineContext().ensureActive()
                    val t = tracks[i]
                    val item = entry.tracks[i]
                    val gap = gaps[i]
                    val srcFile = File(workDir, t.gdiFileName)
                    val dstFile = File(stageDir, "track%02d.bin".format(t.number))

                    if (t.isData) {
                        val prev = tracks.getOrNull(i - 1)
                        val overlap = if (gap > 0 && prev != null) {
                            maxOf(0, (prev.endLba + 1) - (t.startLba - gap))
                        } else {
                            0
                        }
                        val prefix = buildDataPrefix(workDir, prev, t.startLba, gap, overlap, audioShiftSamples = if (prev?.isData == false) hint else 0)
                        writeDataTrack(dstFile, srcFile, prefix)
                        var h = DreamcastRedump.hashFile(dstFile, item.name)
                        if (!matchesDat(item, h) && overlap > 0 && prev?.isData == false) {
                            // 音声オーバーラップを無音（ゼロ）にしたパターンもオフラインで試す
                            val altPrefix = ByteArray(gap * RawSector.SIZE)
                            for (lba in (t.startLba - gap + overlap) until t.startLba) {
                                DreamcastRedump.blankMode1(lba).copyInto(altPrefix, (lba - (t.startLba - gap)) * RawSector.SIZE)
                            }
                            RandomAccessFile(dstFile, "rw").use { raf ->
                                raf.seek(0)
                                raf.write(altPrefix)
                            }
                            val hZero = DreamcastRedump.hashFile(dstFile, item.name)
                            if (matchesDat(item, hZero)) {
                                h = hZero
                            } else if (hint != 0) {
                                // オフセット補正なし（元実装互換）も確認する
                                val unshifted = buildDataPrefix(workDir, prev, t.startLba, gap, overlap, audioShiftSamples = 0)
                                RandomAccessFile(dstFile, "rw").use { raf ->
                                    raf.seek(0)
                                    raf.write(unshifted)
                                }
                                val hUnshifted = DreamcastRedump.hashFile(dstFile, item.name)
                                if (matchesDat(item, hUnshifted)) h = hUnshifted
                            }
                        }
                        if (!matchesDat(item, h)) {
                            say("  Track ${t.number} synth mismatch: got size=${h.size} crc=${h.crc32} sha1=${h.sha1} (gap=$gap, overlap=$overlap)")
                            if (gap > 0) {
                                say(t(R.string.log_gdrom_reread_pregap, t.number))
                                val pre = ByteArray(gap * RawSector.SIZE)
                                var pos = 0
                                if (overlap > 0) {
                                    val ov = driver.readHdRange(t.startLba - gap, t.startLba - gap + overlap, dataMode = false, log = ::say)
                                    ov.copyInto(pre, pos)
                                    pos += ov.size
                                }
                                val rest = driver.readHdRange(t.startLba - gap + overlap, t.startLba, dataMode = true, log = ::say)
                                rest.copyInto(pre, pos)
                                RandomAccessFile(dstFile, "rw").use { raf ->
                                    raf.seek(0)
                                    raf.write(pre)
                                }
                                val h2 = DreamcastRedump.hashFile(dstFile, item.name)
                                if (!matchesDat(item, h2)) {
                                    say("  Track ${t.number} re-read mismatch: got size=${h2.size} crc=${h2.crc32} sha1=${h2.sha1}")
                                    say(t(R.string.log_gdrom_track_mismatch, t.number))
                                    ok = false
                                    break
                                }
                            } else {
                                say(t(R.string.log_gdrom_track_mismatch, t.number))
                                ok = false
                                break
                            }
                        }
                    } else {
                        var aligned = DreamcastRedump.alignAudio(srcFile.readBytes(), item, gap, MAX_AUDIO_SAMPLES, hint)
                        if (aligned == null) {
                            say(t(R.string.log_gdrom_reread_audio, t.number))
                            val raw = if (t.number == 2) {
                                driver.readLdTrack2WithPregap(t.startLba - gap, t.endLba, ::say)
                            } else {
                                val expectedSectors = (item.size / RawSector.SIZE).toInt()
                                driver.readHdRange(t.startLba - gap, t.startLba - gap + expectedSectors, dataMode = false, log = ::say)
                            }
                            aligned = DreamcastRedump.alignAudio(raw, item, 0, MAX_AUDIO_SAMPLES, hint)
                        }
                        if (aligned == null) {
                            say(t(R.string.log_gdrom_track_mismatch, t.number))
                            ok = false
                            break
                        }
                        val (data, shift) = aligned
                        hint = shift
                        dstFile.writeBytes(data)
                        say(t(R.string.log_gdrom_audio_aligned, t.number, shift))
                    }
                    stageFiles += dstFile
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(t(R.string.log_gdrom_convert_error, e.message ?: e.javaClass.simpleName))
                ok = false
            }
            if (ok) return ConvertedRedump(entry, tracks, gaps, stageFiles)
            stageDir.deleteRecursively()
        }
        return null
    }

    private fun buildDataPrefix(
        workDir: File,
        prev: GdTrackInfo?,
        trackStartLba: Int,
        gap: Int,
        overlap: Int,
        audioShiftSamples: Int = 0,
    ): ByteArray {
        if (gap <= 0) return ByteArray(0)
        val out = ByteArray(gap * RawSector.SIZE)
        var pos = 0
        if (overlap > 0 && prev != null) {
            val prevFile = File(workDir, prev.gdiFileName)
            val overlapBytes = overlap * RawSector.SIZE
            val startInPrev = (trackStartLba - gap - prev.startLba).toLong() * RawSector.SIZE
            val shiftedStart = startInPrev - audioShiftSamples.toLong() * 4L
            RandomAccessFile(prevFile, "r").use { raf ->
                val fileLen = raf.length()
                val readStart = maxOf(0L, shiftedStart)
                val dstOffset = maxOf(0L, -shiftedStart).toInt()
                val readEnd = minOf(fileLen, shiftedStart + overlapBytes)
                val toRead = (readEnd - readStart).toInt()
                if (toRead > 0 && dstOffset + toRead <= overlapBytes) {
                    raf.seek(readStart)
                    raf.readFully(out, dstOffset, toRead)
                }
            }
            pos += overlapBytes
        }
        for (lba in (trackStartLba - gap + overlap) until trackStartLba) {
            DreamcastRedump.blankMode1(lba).copyInto(out, pos)
            pos += RawSector.SIZE
        }
        return out
    }

    private fun writeDataTrack(dst: File, src: File, prefix: ByteArray) {
        FileOutputStream(dst).buffered().use { out ->
            if (prefix.isNotEmpty()) out.write(prefix)
            val buf = ByteArray(256 * 1024)
            FileInputStream(src).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
    }

    private suspend fun writeRedumpOutput(converted: ConvertedRedump, startedAt: Long): RipResult {
        val entry = converted.entry
        val baseCandidate = if (useRedumpNames) {
            GameId.sanitize(entry.game).ifBlank { detectedName }
        } else {
            detectedName
        }
        val datTrackNamesMatchBase = entry.tracks.indices.all { i ->
            entry.tracks[i].name == CueSheet.trackFileName(baseCandidate, i + 1, entry.tracks.size)
        }
        val trackFileNames = { base: String ->
            if (useRedumpNames && base == GameId.sanitize(entry.game) && datTrackNamesMatchBase) {
                entry.tracks.map { it.name }
            } else {
                converted.tracks.map { CueSheet.trackFileName(base, it.number, converted.tracks.size) }
            }
        }
        val allFileNames = { base: String ->
            trackFileNames(base).map { "$base/$it" } + listOf("$base/$base.cue", "$base/$base.log")
        }
        val (finalName, replace) = resolveTargetName(baseCandidate, allFileNames)
        val finalTrackNames = trackFileNames(finalName)

        say("")
        val hashes = converted.stageFiles.mapIndexed { i, src ->
            currentCoroutineContext().ensureActive()
            val outPath = "$finalName/${finalTrackNames[i]}"
            copyToOutput(src, outPath, replace).also(::logHashes)
        }

        val cueText = DreamcastRedump.buildCue(converted.tracks, converted.gaps, finalTrackNames)
        val cueBytes = cueText.toByteArray(Charsets.UTF_8)
        val cuePath = "$finalName/$finalName.cue"
        output.create(cuePath, "application/x-cue", replace).use { it.write(cueBytes) }
        val cueHash = Hasher().apply { update(cueBytes) }.finish(cuePath)
        if (entry.cue != null && matchesDat(entry.cue, cueHash)) {
            say(t(R.string.log_cue_match, cuePath))
        }

        val seconds = (System.nanoTime() - startedAt) / 1e9
        say("")
        say(t(R.string.log_done_time, seconds.toInt() / 60, seconds.toInt() % 60))
        say(t(R.string.log_no_read_errors))
        val match = RedumpMatch.Verified(entry.game, entry.dat)
        say(t(R.string.log_match, entry.game))

        output.create("$finalName/$finalName.log", replace = replace).use { it.write(logText.toString().toByteArray()) }
        output.commit()
        return RipResult(finalName, hashes, emptyList(), match)
    }

    private suspend fun writeGdiOutput(
        workDir: File,
        tracks: List<GdTrackInfo>,
        missingOuter: List<Int>,
        startedAt: Long,
    ): RipResult {
        val allFileNames = { base: String ->
            tracks.map { "$base/${it.gdiFileName}" } + listOf("$base/disc.gdi", "$base/$base.log")
        }
        val (finalName, replace) = resolveTargetName(detectedName, allFileNames)

        say("")
        val hashes = tracks.map { t ->
            currentCoroutineContext().ensureActive()
            val src = File(workDir, t.gdiFileName)
            val outPath = "$finalName/${t.gdiFileName}"
            copyToOutput(src, outPath, replace).also(::logHashes)
        }
        val gdiFile = File(workDir, "disc.gdi")
        output.create("$finalName/disc.gdi", replace = replace).use { out ->
            out.write(gdiFile.readBytes())
        }

        val seconds = (System.nanoTime() - startedAt) / 1e9
        say("")
        say(t(R.string.log_done_time, seconds.toInt() / 60, seconds.toInt() % 60))
        if (missingOuter.isEmpty()) {
            say(t(R.string.log_no_read_errors))
        } else {
            say(
                t(
                    R.string.log_bad_sectors,
                    missingOuter.size,
                    missingOuter.take(20).joinToString(),
                    if (missingOuter.size > 20) " …" else "",
                ),
            )
        }

        output.create("$finalName/$finalName.log", replace = replace).use { it.write(logText.toString().toByteArray()) }
        output.commit()
        return RipResult(finalName, hashes, missingOuter, null)
    }

    private suspend fun resolveTargetName(
        base: String,
        fileNames: (String) -> List<String>,
    ): Pair<String, Boolean> {
        val conflicts = fileNames(base).filter(output::exists)
        if (conflicts.isEmpty()) return base to false
        say(t(R.string.log_conflict, conflicts.joinToString()))
        return when (confirmOverwrite(conflicts, ConflictStage.BEFORE_RIP)) {
            OverwriteChoice.OVERWRITE -> {
                say(t(R.string.log_will_overwrite))
                base to true
            }
            OverwriteChoice.RENAME -> {
                val renamed = availableName(base, fileNames, output::exists)
                say(t(R.string.log_save_as, renamed))
                renamed to false
            }
            OverwriteChoice.CANCEL -> throw CancellationException(t(R.string.err_cancel_conflict))
        }
    }

    private fun copyToOutput(src: File, outPath: String, replace: Boolean): FileHashes {
        val hasher = Hasher()
        val buf = ByteArray(256 * 1024)
        HashingOutputStream(output.create(outPath, replace = replace), hasher).use { out ->
            FileInputStream(src).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
        }
        return hasher.finish(outPath)
    }

    private fun matchesDat(item: DatRom, hashes: FileHashes): Boolean =
        (item.size < 0 || item.size == hashes.size) &&
            (item.crc.isEmpty() || item.crc.equals(hashes.crc32, ignoreCase = true)) &&
            item.sha1.equals(hashes.sha1, ignoreCase = true)

    private fun logHashes(hashes: FileHashes) {
        say(t(R.string.log_size, hashes.size))
        say("  CRC32 : ${hashes.crc32}")
        say("  MD5   : ${hashes.md5}")
        say("  SHA-1 : ${hashes.sha1}")
    }

    private fun report(label: String, done: Long, total: Long, sectorSize: Int, startedAt: Long) {
        val now = System.nanoTime()
        if (done < total && now - lastReport < 250_000_000L) return
        lastReport = now
        val elapsed = (now - startedAt) / 1e9
        val bps = if (elapsed > 0) done * sectorSize / elapsed else 0.0
        onProgress(RipProgress(label, done, total, elapsed, bps))
    }

    companion object {
        private const val MIN_TEMP_SPACE_BYTES = 1_500_000_000L // 約 1.5 GB
        private const val MAX_AUDIO_SAMPLES = 588
    }
}
