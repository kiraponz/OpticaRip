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
import java.security.MessageDigest
import java.security.DigestOutputStream
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** 変換結果。 */
data class ChdResult(val path: String, val chdBytes: Long, val sourceBytes: Long, val sources: List<SavedFile>)

/** 保存先から読み戻し、エンコーダーが出力したバイト列と比較する。 */
internal fun verifyWrittenChd(input: InputStream, expected: ByteArray, onBytes: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1 shl 20)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
        onBytes(count)
    }
    if (!digest.digest().contentEquals(expected)) throw IOException(t(R.string.err_chd_mismatch))
}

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

        val fileFrames: (String) -> Int = { name ->
            val file = files[name] ?: throw RipException(t(R.string.err_cue_missing, name))
            if (file.size % CdZlibCodec.MAIN != 0L) throw RipException(t(R.string.err_not_multiple_2352, name))
            (file.size / CdZlibCodec.MAIN).toInt()
        }
        val cdPlan = when {
            disc.cue != null -> {
                val cueText = finder.readCue(disc.cue)
                val isGdRom = CueParser.isGdRomCue(cueText)
                ChdEncoder.plan(CueParser.parse(cueText), isGdRom = isGdRom, fileFrames = fileFrames)
            }
            disc.gdi != null -> {
                ChdEncoder.planGdi(GdiParser.parse(finder.readCue(disc.gdi)), fileFrames)
            }
            else -> null
        }?.also { plan ->
            plan.forEach {
                log(t(R.string.log_chd_track, it.number, it.chdType, it.frames, it.pregap))
            }
        }
        if (cdPlan == null) {
            val image = disc.images.singleOrNull()?.takeIf { it.extension in ISO_EXTENSIONS }
                ?: throw RipException(t(R.string.err_need_cue))
            log(t(R.string.log_chd_dvd))
            return write(disc, image.size) { out, temp, onBytes, check, onSize ->
                open(image).use { ChdEncoder.encodeDvd(it, image.size, temp, out, onBytes, check, onSize) }
            }
        }

        val total = cdPlan.sumOf { it.fileFrames.toLong() } * CdZlibCodec.MAIN
        val stats = CdStats()
        val used = cdPlan.map { files.getValue(it.file) }.distinctBy { it.uri }
        val result = write(disc.copy(images = used), total) { out, temp, onBytes, check, onSize ->
            ChdEncoder.encodeCd(cdPlan, { open(files.getValue(it)) }, temp, out, onBytes, check, stats, onSize)
        }
        val dataFrames = cdPlan.filter { !it.isAudio }.sumOf { it.frames.toLong() }
        log(t(R.string.log_chd_ecc, stats.eccFrames, dataFrames))
        return result
    }

    private suspend fun write(
        disc: SavedDisc,
        total: Long,
        encode: (out: OutputStream, temp: File, onBytes: (Int) -> Unit, check: () -> Unit, onSize: (Long) -> Unit) -> Unit,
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
        var stage = R.string.progress_chd
        var stageStart = startedAt
        var done = 0L
        var lastReport = 0L
        fun report(label: Int, size: Long, n: Int) {
            context.ensureActive()
            val now = System.nanoTime()
            if (stage != label) {
                stage = label
                stageStart = now
                done = 0
                lastReport = 0
            }
            done += n
            if (lastReport == 0L || now - lastReport > 200_000_000 || done == size) {
                lastReport = now
                val seconds = (now - stageStart) / 1e9
                onProgress(RipProgress(t(label), done, size, seconds, done / seconds.coerceAtLeast(0.001)))
            }
        }
        // 圧縮率は事前に確定しない。元サイズを下回るときは警告し、実際の残量も監視する。
        val available = tempDir.usableSpace
        if (available < total) log(t(R.string.log_chd_space, available shr 20, total shr 20))
        if (available < MIN_FREE) throw IOException(t(R.string.err_chd_space))
        val temp = File.createTempFile("chd", ".tmp", tempDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var nextSpaceCheck = 0L
            var payload = 0L
            val counter = CountingOutputStream(DigestOutputStream(output.create(path, replace = replace), digest)) { n ->
                report(R.string.progress_chd_write, payload, n)
            }
            counter.use { out ->
                encode(out, temp, { n ->
                    report(R.string.progress_chd, total, n)
                    if (done >= nextSpaceCheck) {
                        if (tempDir.usableSpace < MIN_FREE) throw IOException(t(R.string.err_chd_space))
                        nextSpaceCheck = done + (16L shl 20)
                    }
                }, { context.ensureActive() }) { size ->
                    payload = size
                    report(R.string.progress_chd_write, size, 0)
                }
            }
            temp.delete()
            context.ensureActive()
            report(R.string.progress_chd_verify, counter.count, 0)
            output.openCreated(path).use { input ->
                verifyWrittenChd(input, digest.digest()) { report(R.string.progress_chd_verify, counter.count, it) }
            }
            context.ensureActive()
            output.commit()
            val seconds = (System.nanoTime() - startedAt) / 1e9
            val sourceBytes = disc.images.sumOf { it.size }
            log(t(R.string.log_done_time, seconds.toInt() / 60, seconds.toInt() % 60))
            log("%s  %.1f MiB → %.1f MiB（%.0f%%）".format(
                path.substringAfterLast('/'), sourceBytes / 1_048_576.0, counter.count / 1_048_576.0,
                counter.count * 100.0 / sourceBytes.coerceAtLeast(1),
            ))
            return ChdResult(path, counter.count, sourceBytes, disc.images + listOfNotNull(disc.cue))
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

    private class CountingOutputStream(private val out: OutputStream, private val onBytes: (Int) -> Unit) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
            onBytes(1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
            onBytes(len)
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    companion object {
        private const val MIN_FREE = 8L shl 20
        private val ISO_EXTENSIONS = setOf("iso", "img")
    }
}
