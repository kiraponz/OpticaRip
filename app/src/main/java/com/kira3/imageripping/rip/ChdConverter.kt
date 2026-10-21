package com.kira3.imageripping.rip

import android.content.ContentResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** 変換結果。 */
data class ChdResult(val path: String, val chdBytes: Long, val sourceBytes: Long)

/**
 * 保存済みのディスク（CDはBIN + CUE、DVDはISO）をCHDに変換する。
 * CHDは元のファイルと同じフォルダに、同じ名前で書く。元のファイルには手を付けない。
 */
class ChdConverter(
    private val finder: SavedDiscFinder,
    private val resolver: ContentResolver,
    private val output: OutputTarget,
    private val tempDir: File,
    private val log: (String) -> Unit,
    private val onProgress: (RipProgress) -> Unit,
    private val confirmOverwrite: suspend (conflicts: List<String>, stage: ConflictStage) -> OverwriteChoice,
) {
    suspend fun convert(disc: SavedDisc): ChdResult {
        log(t(R.string.log_chd_header, disc.name))
        disc.missing.firstOrNull()?.let { throw RipException(t(R.string.err_cue_missing, it)) }
        if (disc.images.isEmpty()) throw RipException(t(R.string.err_nothing_to_convert))
        val files = disc.images.associateBy { it.name }
        files.values.firstOrNull { it.size < 0 }?.let { throw RipException(t(R.string.err_unknown_size, it.name)) }

        val cdPlan = disc.cue?.let { cue ->
            val plan = ChdEncoder.plan(CueParser.parse(finder.readCue(cue))) { name ->
                val file = files[name] ?: throw RipException(t(R.string.err_cue_missing, name))
                if (file.size % CdZlibCodec.MAIN != 0L) throw RipException(t(R.string.err_not_multiple_2352, name))
                (file.size / CdZlibCodec.MAIN).toInt()
            }
            plan.forEach {
                log(t(R.string.log_chd_track, it.number, it.chdType, it.frames, it.pregap))
            }
            plan
        }
        if (cdPlan == null) {
            val image = disc.images.singleOrNull()?.takeIf { it.extension in ISO_EXTENSIONS }
                ?: throw RipException(t(R.string.err_need_cue))
            log(t(R.string.log_chd_dvd))
            return write(disc, image.size) { out, temp, onBytes, check ->
                open(image).use { ChdEncoder.encodeDvd(it, image.size, temp, out, onBytes, check) }
            }
        }

        val total = cdPlan.sumOf { it.frames.toLong() } * CdZlibCodec.MAIN
        val stats = CdStats()
        val result = write(disc, total) { out, temp, onBytes, check ->
            ChdEncoder.encodeCd(cdPlan, { open(files.getValue(it)) }, temp, out, onBytes, check, stats)
        }
        val dataFrames = cdPlan.filter { !it.isAudio }.sumOf { it.frames.toLong() }
        log(t(R.string.log_chd_ecc, stats.eccFrames, dataFrames))
        return result
    }

    private suspend fun write(
        disc: SavedDisc,
        total: Long,
        encode: (out: OutputStream, temp: File, onBytes: (Int) -> Unit, check: () -> Unit) -> Unit,
    ): ChdResult {
        val prefix = disc.folder?.let { "$it/" }.orEmpty()
        val fileName = { base: String -> listOf("$prefix$base.chd") }
        var name = disc.baseName
        var replace = false
        val conflicts = fileName(name).filter(output::exists)
        if (conflicts.isNotEmpty()) {
            log(t(R.string.log_conflict, conflicts.joinToString()))
            when (confirmOverwrite(conflicts, ConflictStage.BEFORE_RIP)) {
                OverwriteChoice.OVERWRITE -> {
                    log(t(R.string.log_chd_overwrite))
                    replace = true
                }
                OverwriteChoice.RENAME -> {
                    name = availableName(name, fileName, output::exists)
                    log(t(R.string.log_save_as, name))
                }
                OverwriteChoice.CANCEL -> throw CancellationException(t(R.string.err_cancel_conflict))
            }
        }
        val path = fileName(name).single()

        val context = currentCoroutineContext()
        val startedAt = System.nanoTime()
        var done = 0L
        var lastReport = 0L
        val onBytes: (Int) -> Unit = { n ->
            done += n
            val now = System.nanoTime()
            if (now - lastReport > 200_000_000 || done >= total) {
                lastReport = now
                val seconds = (now - startedAt) / 1e9
                onProgress(RipProgress(t(R.string.progress_chd), done, total, seconds, done / seconds.coerceAtLeast(0.001)))
            }
        }
        val temp = File.createTempFile("chd", ".tmp", tempDir)
        try {
            val counter = CountingOutputStream(output.create(path, replace = replace))
            counter.use { encode(it, temp, onBytes) { context.ensureActive() } }
            output.commit()
            val seconds = (System.nanoTime() - startedAt) / 1e9
            val sourceBytes = disc.images.sumOf { it.size }
            log(t(R.string.log_done_time, seconds.toInt() / 60, seconds.toInt() % 60))
            log("%s  %.1f MiB → %.1f MiB（%.0f%%）".format(
                path.substringAfterLast('/'), sourceBytes / 1_048_576.0, counter.count / 1_048_576.0,
                counter.count * 100.0 / sourceBytes.coerceAtLeast(1),
            ))
            return ChdResult(path, counter.count, sourceBytes)
        } catch (e: Throwable) {
            output.deleteCreated()
            throw e
        } finally {
            temp.delete()
        }
    }

    private fun open(file: SavedFile): InputStream =
        resolver.openInputStream(file.uri) ?: throw IOException(t(R.string.err_cannot_open, file.name))

    private val SavedFile.extension get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    companion object {
        private val ISO_EXTENSIONS = setOf("iso", "img")
    }
}
