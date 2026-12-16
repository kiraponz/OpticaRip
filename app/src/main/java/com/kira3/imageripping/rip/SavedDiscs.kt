package com.kira3.imageripping.rip

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.util.Locale
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** CUEの順で参照先だけを選ぶ。同名の別ファイルを勝手に選ばない。 */
internal fun <T> cueSources(names: List<String>, files: List<T>, nameOf: (T) -> String): List<T> {
    val byName = files.groupBy(nameOf)
    return names.distinct().mapNotNull { name ->
        val candidates = byName[name] ?: return@mapNotNull null
        candidates.singleOrNull() ?: throw IOException(t(R.string.err_ambiguous_source, name))
    }
}

/** 保存済みの1ファイル。 */
data class SavedFile(val name: String, val uri: Uri, val size: Long)

/**
 * 照合・変換の対象にする1枚分のファイル。
 * @param images 照合するイメージ（BIN / ISO など）。CUEがあればそこに書かれた順
 * @param missing CUEに書かれているのに見つからなかったファイル
 * @param folder ファイルがある、保存先の直下のフォルダ名。保存先の直下にあるか、場所が分からなければ null
 */
data class SavedDisc(
    val name: String,
    val images: List<SavedFile>,
    val cue: SavedFile?,
    val missing: List<String> = emptyList(),
    val folder: String? = null,
    val gdi: SavedFile? = null,
) {
    val totalBytes get() = images.sumOf { it.size.coerceAtLeast(0) } + (cue?.size?.coerceAtLeast(0) ?: 0)

    /** 拡張子を除いたファイル名。変換後のファイル名に使う。 */
    val baseName get() = when {
        gdi != null && gdi.name.equals("disc.gdi", ignoreCase = true) && !folder.isNullOrBlank() -> folder
        gdi != null -> gdi.name.substringBeforeLast('.')
        else -> (cue ?: images.first()).name.substringBeforeLast('.')
    }

    companion object {
        /**
         * 同じ場所にあるファイルを、CUEごとにまとめる。CUEから参照されていないイメージは1つずつ別のディスクにする。
         * @param readText CUEの中身を読む
         */
        fun group(files: List<SavedFile>, readText: (SavedFile) -> String): List<SavedDisc> {
            val byName = files.associateBy { it.name }
            val used = mutableSetOf<String>()
            val discs = files.filter { it.isCue }.map { cue ->
                val referenced = runCatching { CueSheet.referencedFiles(readText(cue)) }.getOrDefault(emptyList())
                used += cue.name
                used += referenced
                SavedDisc(
                    name = cue.name.substringBeforeLast('.'),
                    images = referenced.mapNotNull { byName[it] },
                    cue = cue,
                    missing = referenced.filter { it !in byName },
                )
            }
            // GDI が参照しているトラックファイルは通常照合の単独イメージ扱いから除外する
            files.filter { it.isGdi }.forEach { gdi ->
                used += gdi.name
                runCatching { GdiParser.parse(readText(gdi)) }.getOrDefault(emptyList()).forEach { used += it.fileName }
            }
            val loose = files.filter { it.name !in used && it.isImage }.map { SavedDisc(it.name, listOf(it), null) }
            return (discs + loose).sortedBy { it.name.lowercase(Locale.ROOT) }
        }
    }
}

/** .gdi ファイルの1トラック行。 */
data class GdiEntry(
    val number: Int,
    val startLba: Int,
    val control: Int,
    val sectorSize: Int,
    val fileName: String,
)

object GdiParser {
    private val LINE = Regex("""^\s*(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(?:"([^"]+)"|(\S+))\s+\d+\s*$""")

    fun parse(text: String): List<GdiEntry> {
        val lines = text.removePrefix("\uFEFF").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            val m = LINE.matchEntire(line) ?: return@mapNotNull null
            GdiEntry(
                number = m.groupValues[1].toInt(),
                startLba = m.groupValues[2].toInt(),
                control = m.groupValues[3].toInt(),
                sectorSize = m.groupValues[4].toInt(),
                fileName = m.groupValues[5].ifEmpty { m.groupValues[6] },
            )
        }
    }
}

data class SavedGdiTrack(
    val number: Int,
    val startLba: Int,
    val control: Int,
    val sectorSize: Int,
    val file: SavedFile,
)

data class SavedGdiDisc(
    val name: String,
    val gdi: SavedFile,
    val tracks: List<SavedGdiTrack>,
    val missing: List<String> = emptyList(),
)

private val SavedFile.extension get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
private val SavedFile.isCue get() = extension == "cue"
private val SavedFile.isGdi get() = extension == "gdi"
private val SavedFile.isImage get() = extension in setOf("bin", "iso", "img")

/** SAFのフォルダやファイルから、照合できるディスクを集める。 */
class SavedDiscFinder(private val resolver: ContentResolver) {

    /** 保存先フォルダの直下と、その中のフォルダ（CDの吸い出し）を調べる。 */
    fun list(treeUri: Uri): List<SavedDisc> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val (dirs, files) = children(treeUri, rootId).partition { it.second }
        val inRoot = SavedDisc.group(files.map { it.first }, ::readText)
        val inFolders = dirs.flatMap { (dir, _) ->
            val id = DocumentsContract.getDocumentId(dir.uri)
            SavedDisc.group(children(treeUri, id).filter { !it.second }.map { it.first }, ::readText)
                // フォルダに1枚だけならフォルダ名で表示する
                .let { discs ->
                    if (discs.size == 1) listOf(discs[0].copy(name = dir.name + "/", folder = dir.name))
                    else discs.map { it.copy(name = "${dir.name}/${it.name}", folder = dir.name) }
                }
        }
        return (inFolders + inRoot).sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /** 保存先（または選択したフォルダ）の直下および1階層下から GDI ディスクを探す。 */
    fun listGdi(treeUri: Uri): List<SavedGdiDisc> {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val (dirs, files) = children(treeUri, rootId).partition { it.second }
        val rootName = runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
            resolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val inRoot = groupGdi(files.map { it.first }, folderLabel = rootName)
        val inFolders = dirs.flatMap { (dir, _) ->
            val id = DocumentsContract.getDocumentId(dir.uri)
            groupGdi(children(treeUri, id).filter { !it.second }.map { it.first }, folderLabel = dir.name)
        }
        return (inFolders + inRoot).sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    private fun groupGdi(files: List<SavedFile>, folderLabel: String?): List<SavedGdiDisc> {
        val byName = files.associateBy { it.name }
        val gdiFiles = files.filter { it.isGdi }
        return gdiFiles.map { gdi ->
            val entries = runCatching { GdiParser.parse(readText(gdi)) }.getOrDefault(emptyList())
            val missing = entries.map { it.fileName }.filter { it !in byName }
            val tracks = entries.mapNotNull { e ->
                val f = byName[e.fileName] ?: return@mapNotNull null
                SavedGdiTrack(e.number, e.startLba, e.control, e.sectorSize, f)
            }
            val label = if (gdiFiles.size == 1 && !folderLabel.isNullOrBlank()) folderLabel else gdi.name.substringBeforeLast('.')
            SavedGdiDisc(label, gdi, tracks, missing)
        }
    }

    /** ユーザーが選んだファイルを1枚分としてまとめる（CUEを選んでいれば、その中の順に並べる）。 */
    fun fromPicked(uris: List<Uri>): SavedDisc {
        val files = uris.distinct().map { uri ->
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) SavedFile(c.getString(0) ?: uri.lastPathSegment ?: "?", uri, if (c.isNull(1)) -1 else c.getLong(1)) else null
            } ?: SavedFile(uri.lastPathSegment ?: "?", uri, -1)
        }
        if (files.count { it.isCue } > 1) throw IOException(t(R.string.err_multiple_cues))
        val cue = files.firstOrNull { it.isCue }
        val gdi = files.firstOrNull { it.isGdi }
        if (gdi != null && cue == null) {
            val others = files.filter { it !== gdi }
            val order = GdiParser.parse(readText(gdi)).map { it.fileName }
            val images = cueSources(order, others) { it.name }
            return SavedDisc(gdi.name.substringBeforeLast('.'), images, null, order - images.map { it.name }.toSet(), gdi = gdi)
        }
        val others = files.filter { it !== cue }
        if (cue == null) return SavedDisc(files.first().name.substringBeforeLast('.'), others, null)
        val order = CueSheet.referencedFiles(readText(cue))
        val images = cueSources(order, others) { it.name }
        return SavedDisc(cue.name.substringBeforeLast('.'), images, cue, order - images.map { it.name }.toSet())
    }

    /** [files] を削除する。削除できなかったファイルを返す。 */
    fun delete(files: List<SavedFile>): List<SavedFile> =
        files.filterNot { runCatching { DocumentsContract.deleteDocument(resolver, it.uri) }.getOrDefault(false) }

    fun readCue(file: SavedFile): String = readText(file)

    private fun children(treeUri: Uri, parentId: String): List<Pair<SavedFile, Boolean>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val result = mutableListOf<Pair<SavedFile, Boolean>>()
        resolver.query(uri, columns, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val doc = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                val size = if (c.isNull(3)) -1 else c.getLong(3)
                result += SavedFile(c.getString(1), doc, size) to (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
        return result
    }

    private fun readText(file: SavedFile): String =
        resolver.openInputStream(file.uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: throw IOException(t(R.string.err_cannot_open, file.name))

    /** [file] のハッシュを計算する。[onBytes] には読んだバイト数を渡す。 */
    suspend fun hash(file: SavedFile, onBytes: (Int) -> Unit): FileHashes {
        val hasher = Hasher()
        val buffer = ByteArray(1 shl 20)
        resolver.openInputStream(file.uri)?.use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                hasher.update(buffer, 0, n)
                onBytes(n)
            }
        } ?: throw IOException(t(R.string.err_cannot_open, file.name))
        return hasher.finish(file.name)
    }
}

/** 複数ディスクを一括照合したときの集計。 */
data class BatchVerifySummary(
    val total: Int,
    val verified: Int,
    val partial: Int,
    val notFound: Int,
    val failed: Int,
)

/** 保存済みのディスクをDATと照合する。 */
class SavedDiscVerifier(
    private val finder: SavedDiscFinder,
    private val index: RedumpIndex,
    private val log: (String) -> Unit,
    private val onProgress: (RipProgress) -> Unit,
) {
    /** 複数のディスクを順に照合し、2枚以上なら最後に集計をログへ出す。 */
    suspend fun verifyAll(discs: List<SavedDisc>): BatchVerifySummary {
        if (discs.isEmpty()) throw IOException(t(R.string.err_nothing_to_verify))
        if (discs.size == 1) {
            return when (verify(discs[0])) {
                is RedumpMatch.Verified -> BatchVerifySummary(1, 1, 0, 0, 0)
                is RedumpMatch.Partial -> BatchVerifySummary(1, 0, 1, 0, 0)
                RedumpMatch.NotFound -> BatchVerifySummary(1, 0, 0, 1, 0)
            }
        }
        var verified = 0
        var partial = 0
        var notFound = 0
        var failed = 0
        discs.forEachIndexed { i, disc ->
            currentCoroutineContext().ensureActive()
            if (i > 0) log("")
            log(t(R.string.log_verify_batch_item, i + 1, discs.size, disc.name))
            try {
                when (verify(disc)) {
                    is RedumpMatch.Verified -> verified++
                    is RedumpMatch.Partial -> partial++
                    RedumpMatch.NotFound -> notFound++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                log(t(R.string.log_aborted, e.message ?: e.javaClass.simpleName))
            }
        }
        log("")
        log(t(R.string.log_verify_batch_summary, discs.size, verified, partial, notFound, failed))
        return BatchVerifySummary(discs.size, verified, partial, notFound, failed)
    }

    suspend fun verify(disc: SavedDisc): RedumpMatch {
        log(t(R.string.log_verify_header, disc.name))
        disc.missing.firstOrNull()?.let { throw IOException(t(R.string.err_cue_missing, it)) }
        if (disc.images.isEmpty()) throw IOException(t(R.string.err_nothing_to_verify))

        val total = disc.totalBytes
        var done = 0L
        val startedAt = System.nanoTime()
        var lastReport = 0L
        val files = disc.images + listOfNotNull(disc.cue)
        val hashes = files.mapIndexed { i, file ->
            log(t(R.string.log_hashing, file.name))
            finder.hash(file) { n ->
                done += n
                val now = System.nanoTime()
                if (now - lastReport > 200_000_000) {
                    lastReport = now
                    val seconds = (now - startedAt) / 1e9
                    onProgress(RipProgress(t(R.string.progress_verify, i + 1, files.size), done, total, seconds, done / seconds.coerceAtLeast(0.001)))
                }
            }.also {
                log("  CRC32 ${it.crc32}  SHA-1 ${it.sha1}")
            }
        }
        log("")
        val images = hashes.take(disc.images.size)
        val match = index.report(images, log)
        hashes.getOrNull(disc.images.size)?.let { cue ->
            log(if (index.lookup(cue) != null) t(R.string.log_cue_match, cue.fileName) else t(R.string.log_cue_differs, cue.fileName))
        }
        return match
    }
}
