package com.kira3.imageripping.rip

import com.kira3.imageripping.R
import com.kira3.imageripping.drive.GdTrackInfo
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.t
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID

/** オフライン GDI 変換の入力トラック（Android の Uri に依存しない形）。 */
data class GdiTrackSource(
    val number: Int,
    val startLba: Int,
    val control: Int,
    val sectorSize: Int,
    val name: String,
    val size: Long,
    val open: () -> InputStream,
)

data class GdiSource(
    val name: String,
    val tracks: List<GdiTrackSource>,
    val missing: List<String> = emptyList(),
)

/**
 * 保存済みの Dreamcast GDI フォルダ（`disc.gdi` + 各トラック）を、
 * ドライブを使わずにオフラインで Redump BIN/CUE へ変換・完全一致照合する。
 */
class GdiToRedumpConverter(
    private val output: OutputTarget,
    private val tempDir: File,
    private val redump: RedumpIndex,
    private val useRedumpNames: Boolean,
    private val log: (String) -> Unit,
    private val onProgress: (RipProgress) -> Unit,
    private val confirmOverwrite: suspend (conflicts: List<String>, stage: ConflictStage) -> OverwriteChoice,
) {
    private val logText = StringBuilder()
    private var lastReport = 0L

    private fun say(line: String) {
        logText.append(line).append('\n')
        log(line)
    }

    suspend fun convert(gdi: SavedGdiDisc, openInput: (SavedFile) -> InputStream): RipResult = convert(
        GdiSource(
            name = gdi.name,
            missing = gdi.missing,
            tracks = gdi.tracks.map { trk ->
                GdiTrackSource(trk.number, trk.startLba, trk.control, trk.sectorSize, trk.file.name, trk.file.size) {
                    openInput(trk.file)
                }
            },
        ),
    )

    suspend fun convert(gdi: GdiSource): RipResult {
        say(t(R.string.log_gdi_convert_header, gdi.name))
        gdi.missing.firstOrNull()?.let { throw RipException(t(R.string.err_cue_missing, it)) }
        if (gdi.tracks.size < 3) throw RipException(t(R.string.err_gdi_invalid))
        if (gdi.tracks.any { it.sectorSize != RawSector.SIZE }) throw RipException(t(R.string.err_gdi_sector_size))
        if (tempDir.usableSpace < MIN_TEMP_SPACE_BYTES) {
            throw RipException(t(R.string.err_gdrom_no_space, tempDir.usableSpace / (1024 * 1024)))
        }

        val workDir = File(tempDir, "gdi2redump-${UUID.randomUUID()}")
        workDir.mkdirs()
        val startedAt = System.nanoTime()
        try {
            // 1. Track 1 を一時コピーしながら SHA-1 を算出し、全トラックのサイズを確定させる
            val trackInfos = gdi.tracks.map { trk ->
                val size = trk.size
                if (size <= 0 || size % RawSector.SIZE != 0L) {
                    throw RipException(t(R.string.err_not_multiple_2352, trk.name))
                }
                val sectors = (size / RawSector.SIZE).toInt()
                GdTrackInfo(trk.number, trk.control, trk.startLba, trk.startLba + sectors - 1)
            }
            val totalBytes = gdi.tracks.sumOf { it.size }
            var processedBytes = 0L

            val t1File = File(workDir, "src_track01.bin")
            val t1Hash = copyFromSourceWithHash(gdi.tracks[0], t1File) { n ->
                processedBytes += n
                report(t(R.string.progress_gdi_convert), processedBytes, totalBytes, startedAt)
            }

            val candidates = redump.findDreamcastEntries(t1Hash.sha1, trackInfos.size)
            if (candidates.isEmpty()) {
                throw RipException(t(R.string.err_gdi_no_dat_match))
            }

            var lastFailure: String? = null
            for (entry in candidates) {
                val gaps = DreamcastRedump.computeGaps(trackInfos, entry) ?: continue
                val stageDir = File(workDir, "stage-${UUID.randomUUID()}")
                stageDir.mkdirs()
                say(t(R.string.log_gdrom_converting_redump, entry.game))

                var hint = 0
                val rawAudioByTrack = mutableMapOf<Int, ByteArray>()
                val stageFiles = mutableListOf<File>()
                var allMatched = true

                for (i in trackInfos.indices) {
                    currentCoroutineContext().ensureActive()
                    val t = trackInfos[i]
                    val gdiTrk = gdi.tracks[i]
                    val item = entry.tracks[i]
                    val gap = gaps[i]
                    val dstFile = File(stageDir, "track%02d.bin".format(t.number))

                    if (t.isData) {
                        val prev = trackInfos.getOrNull(i - 1)
                        val overlap = if (gap > 0 && prev != null) {
                            maxOf(0, (prev.endLba + 1) - (t.startLba - gap))
                        } else {
                            0
                        }
                        val prevAudio = if (overlap > 0 && prev != null && !prev.isData) rawAudioByTrack[prev.number] else null
                        val prefix = buildDataPrefixFromMemory(prev, prevAudio, t.startLba, gap, overlap, if (prev?.isData == false) hint else 0)

                        var h = if (i == 0 && prefix.isEmpty()) {
                            t1File.copyTo(dstFile, overwrite = true)
                            t1Hash
                        } else {
                            writeDataTrackFromSource(dstFile, gdiTrk, prefix) { n ->
                                processedBytes += n
                                report(t(R.string.progress_gdi_convert), processedBytes, totalBytes, startedAt)
                            }
                        }

                        if (!matchesDat(item, h) && overlap > 0 && prev?.isData == false) {
                            // 無音オーバーラップ版・未シフト版もオフラインで試す
                            val altZero = buildDataPrefixFromMemory(null, null, t.startLba, gap, overlap, 0)
                            overwritePrefix(dstFile, altZero)
                            val hZero = DreamcastRedump.hashFile(dstFile, item.name)
                            if (matchesDat(item, hZero)) {
                                h = hZero
                            } else if (hint != 0 && prevAudio != null) {
                                val altUnshifted = buildDataPrefixFromMemory(prev, prevAudio, t.startLba, gap, overlap, 0)
                                overwritePrefix(dstFile, altUnshifted)
                                val hUnshifted = DreamcastRedump.hashFile(dstFile, item.name)
                                if (matchesDat(item, hUnshifted)) h = hUnshifted
                            }
                        }

                        if (!matchesDat(item, h)) {
                            lastFailure = t(R.string.err_gdi_track_needs_disc, t.number)
                            say(lastFailure)
                            allMatched = false
                            break
                        }
                    } else {
                        val rawAudio = rawAudioByTrack.getOrPut(t.number) {
                            readAllFromSource(gdiTrk) { n ->
                                processedBytes += n
                                report(t(R.string.progress_gdi_convert), processedBytes, totalBytes, startedAt)
                            }
                        }
                        val aligned = DreamcastRedump.alignAudio(rawAudio, item, gap, MAX_AUDIO_SAMPLES, hint)
                        if (aligned == null) {
                            lastFailure = t(R.string.err_gdi_track_needs_disc, t.number)
                            say(lastFailure)
                            allMatched = false
                            break
                        }
                        val (data, shift) = aligned
                        hint = shift
                        dstFile.writeBytes(data)
                        say(t(R.string.log_gdrom_audio_aligned, t.number, shift))
                    }
                    stageFiles += dstFile
                }

                if (allMatched) {
                    return writeOutput(entry, trackInfos, gaps, stageFiles, gdi.name, startedAt)
                }
                stageDir.deleteRecursively()
            }

            throw RipException(lastFailure ?: t(R.string.err_gdi_no_dat_match))
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun writeOutput(
        entry: DreamcastDatEntry,
        tracks: List<GdTrackInfo>,
        gaps: IntArray,
        stageFiles: List<File>,
        fallbackName: String,
        startedAt: Long,
    ): RipResult {
        val baseCandidate = if (useRedumpNames) {
            GameId.sanitize(entry.game).ifBlank { fallbackName }
        } else {
            GameId.sanitize(fallbackName).ifBlank { GameId.sanitize(entry.game) }
        }
        val datTrackNamesMatchBase = entry.tracks.indices.all { i ->
            entry.tracks[i].name == CueSheet.trackFileName(baseCandidate, i + 1, entry.tracks.size)
        }
        val trackFileNames = { base: String ->
            if (useRedumpNames && base == GameId.sanitize(entry.game) && datTrackNamesMatchBase) {
                entry.tracks.map { it.name }
            } else {
                tracks.map { CueSheet.trackFileName(base, it.number, tracks.size) }
            }
        }
        val allFileNames = { base: String ->
            trackFileNames(base).map { "$base/$it" } + listOf("$base/$base.cue", "$base/$base.log")
        }
        val (finalName, replace) = resolveTargetName(baseCandidate, allFileNames)
        val finalTrackNames = trackFileNames(finalName)

        say("")
        val hashes = stageFiles.mapIndexed { i, src ->
            currentCoroutineContext().ensureActive()
            val outPath = "$finalName/${finalTrackNames[i]}"
            copyToOutput(src, outPath, replace).also(::logHashes)
        }

        val cueText = DreamcastRedump.buildCue(tracks, gaps, finalTrackNames)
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
        val match = RedumpMatch.Verified(entry.game, entry.dat)
        say(t(R.string.log_match, entry.game))

        output.create("$finalName/$finalName.log", replace = replace).use { it.write(logText.toString().toByteArray()) }
        output.commit()
        return RipResult(finalName, hashes, emptyList(), match)
    }

    private fun buildDataPrefixFromMemory(
        prev: GdTrackInfo?,
        prevAudio: ByteArray?,
        trackStartLba: Int,
        gap: Int,
        overlap: Int,
        audioShiftSamples: Int,
    ): ByteArray {
        if (gap <= 0) return ByteArray(0)
        val out = ByteArray(gap * RawSector.SIZE)
        var pos = 0
        if (overlap > 0 && prev != null && prevAudio != null) {
            val overlapBytes = overlap * RawSector.SIZE
            val startInPrev = (trackStartLba - gap - prev.startLba) * RawSector.SIZE
            val shiftedStart = startInPrev - audioShiftSamples * 4
            val readStart = maxOf(0, shiftedStart)
            val dstOffset = maxOf(0, -shiftedStart)
            val readEnd = minOf(prevAudio.size, shiftedStart + overlapBytes)
            val toRead = readEnd - readStart
            if (toRead > 0 && dstOffset + toRead <= overlapBytes) {
                prevAudio.copyInto(out, dstOffset, readStart, readStart + toRead)
            }
            pos += overlapBytes
        } else if (overlap > 0) {
            pos += overlap * RawSector.SIZE
        }
        for (lba in (trackStartLba - gap + overlap) until trackStartLba) {
            DreamcastRedump.blankMode1(lba).copyInto(out, pos)
            pos += RawSector.SIZE
        }
        return out
    }

    private fun overwritePrefix(file: File, prefix: ByteArray) {
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(prefix)
        }
    }

    private suspend fun copyFromSourceWithHash(src: GdiTrackSource, dst: File, onBytes: (Int) -> Unit): FileHashes {
        val hasher = Hasher()
        val buf = ByteArray(256 * 1024)
        FileOutputStream(dst).buffered().use { out ->
            src.open().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    hasher.update(buf, 0, n)
                    onBytes(n)
                }
            }
        }
        return hasher.finish(src.name)
    }

    private suspend fun writeDataTrackFromSource(
        dst: File,
        src: GdiTrackSource,
        prefix: ByteArray,
        onBytes: (Int) -> Unit,
    ): FileHashes {
        val hasher = Hasher()
        val buf = ByteArray(256 * 1024)
        FileOutputStream(dst).buffered().use { out ->
            if (prefix.isNotEmpty()) {
                out.write(prefix)
                hasher.update(prefix)
            }
            src.open().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    hasher.update(buf, 0, n)
                    onBytes(n)
                }
            }
        }
        return hasher.finish(src.name)
    }

    private suspend fun readAllFromSource(src: GdiTrackSource, onBytes: (Int) -> Unit): ByteArray {
        val size = src.size.coerceAtLeast(0).toInt()
        val out = ByteArray(size)
        var pos = 0
        src.open().use { input ->
            while (pos < size) {
                currentCoroutineContext().ensureActive()
                val n = input.read(out, pos, minOf(256 * 1024, size - pos))
                if (n < 0) break
                pos += n
                onBytes(n)
            }
        }
        return if (pos == size) out else out.copyOf(pos)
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

    private fun report(label: String, done: Long, total: Long, startedAt: Long) {
        val now = System.nanoTime()
        if (done < total && now - lastReport < 250_000_000L) return
        lastReport = now
        val elapsed = (now - startedAt) / 1e9
        val bps = if (elapsed > 0) done / elapsed else 0.0
        onProgress(RipProgress(label, done, total, elapsed, bps))
    }

    companion object {
        private const val MIN_TEMP_SPACE_BYTES = 1_500_000_000L
        private const val MAX_AUDIO_SAMPLES = 588
    }
}
