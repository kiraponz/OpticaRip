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
        log("■ CHD変換: ${disc.name}")
        disc.missing.firstOrNull()?.let { throw RipException("CUEに書かれたファイルがありません: $it") }
        if (disc.images.isEmpty()) throw RipException("変換するファイルがありません")
        val files = disc.images.associateBy { it.name }
        files.values.firstOrNull { it.size < 0 }?.let { throw RipException("${it.name} の大きさが分かりません") }

        val cdPlan = disc.cue?.let { cue ->
            val plan = ChdEncoder.plan(CueParser.parse(finder.readCue(cue))) { name ->
                val file = files[name] ?: throw RipException("CUEに書かれたファイルがありません: $name")
                if (file.size % CdZlibCodec.MAIN != 0L) throw RipException("$name の大きさが2352バイトの倍数ではありません")
                (file.size / CdZlibCodec.MAIN).toInt()
            }
            plan.forEach {
                log("トラック %02d %-9s %dフレーム（プリギャップ %d）".format(it.number, it.chdType, it.frames, it.pregap))
            }
            plan
        }
        if (cdPlan == null) {
            val image = disc.images.singleOrNull()?.takeIf { it.extension in ISO_EXTENSIONS }
                ?: throw RipException("BINをCHDにするにはCUEが必要です")
            log("2048バイト/セクタのイメージとして変換します（DVD形式のCHD）")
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
        log("ECCを省いたセクタ: ${stats.eccFrames} / データトラック $dataFrames")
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
            log("保存先に同名のファイルがあります: ${conflicts.joinToString()}")
            when (confirmOverwrite(conflicts, ConflictStage.BEFORE_RIP)) {
                OverwriteChoice.OVERWRITE -> {
                    log("→ 上書きします（変換が成功したときだけ置き換えます）")
                    replace = true
                }
                OverwriteChoice.RENAME -> {
                    name = availableName(name, fileName, output::exists)
                    log("→ 別名で保存します: $name")
                }
                OverwriteChoice.CANCEL -> throw CancellationException("同名のファイルがあるため中止しました")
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
                onProgress(RipProgress("CHD変換", done, total, seconds, done / seconds.coerceAtLeast(0.001)))
            }
        }
        val temp = File.createTempFile("chd", ".tmp", tempDir)
        try {
            val counter = CountingOutputStream(output.create(path, replace = replace))
            counter.use { encode(it, temp, onBytes) { context.ensureActive() } }
            output.commit()
            val seconds = (System.nanoTime() - startedAt) / 1e9
            val sourceBytes = disc.images.sumOf { it.size }
            log("完了: %d分%02d秒".format(seconds.toInt() / 60, seconds.toInt() % 60))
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
        resolver.openInputStream(file.uri) ?: throw IOException("${file.name} を開けません")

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
