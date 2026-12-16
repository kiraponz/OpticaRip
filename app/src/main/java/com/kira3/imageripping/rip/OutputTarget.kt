package com.kira3.imageripping.rip

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.io.OutputStream
import com.kira3.imageripping.R
import com.kira3.imageripping.Tasks
import com.kira3.imageripping.t

/**
 * 吸い出したファイルの書き出し先。ファイル名は "フォルダ/ファイル" の形で1階層までのフォルダを含められ、
 * フォルダは必要に応じて作られる。
 */
interface OutputTarget {
    fun exists(fileName: String): Boolean

    /**
     * @param replace 同名のファイルがあれば置き換える。置き換えは [commit] まで保留され、
     *   それまでは既存のファイルに手を付けない
     */
    fun create(fileName: String, mimeType: String = "application/octet-stream", replace: Boolean = false): OutputStream

    /** 確定前の出力を読み戻す。 */
    fun openCreated(fileName: String): InputStream

    /**
     * このセッションで作った [fileName] を [newName] に変える。実際の変更は [commit] で行う。
     * @param replace [newName] のファイルが既にあれば置き換える
     */
    fun rename(fileName: String, newName: String, replace: Boolean = false)

    /** すべて書き終わったときに呼ぶ。保留していた置き換えと名前の変更を確定する。 */
    fun commit()

    /** 作成したファイルをすべて消す（中止・失敗時の後始末）。置き換え予定だった既存のファイルは残る。 */
    fun deleteCreated()
}

/** 同名のファイルがあったときの選択。 */
enum class OverwriteChoice { OVERWRITE, RENAME, CANCEL }

/** 同名のファイルについて、どの時点で尋ねているか。選択肢の意味が変わる。 */
enum class ConflictStage {
    /** 吸い出しの前。CANCEL は吸い出しの中止。 */
    BEFORE_RIP,
    /** 吸い出し後、Redumpのタイトル名に変えようとしたとき。CANCEL は「名前を変えない」。 */
    REDUMP_NAME,
    /** 吸い出し後、仮の名前から本来の名前に変えようとしたとき。CANCEL は仮の名前のまま残す（別名で保存と同じ）。 */
    AFTER_RIP,
}

/**
 * [fileNames] で作るファイルがどれも既存と重ならない名前を探す（"名前 (2)"、"名前 (3)"…）。
 */
fun availableName(base: String, fileNames: (String) -> List<String>, exists: (String) -> Boolean): String {
    var n = 2
    while (true) {
        val candidate = "$base ($n)"
        if (fileNames(candidate).none(exists)) return candidate
        n++
    }
}

/** SAFのリネームはURIを変更しうる。退避先のURIは復旧が終わるまで保持する。 */
internal fun <T> commitWithBackups(
    originals: List<Pair<T, String>>,
    rename: (T, String) -> T,
    delete: (T) -> Boolean,
    discardNew: () -> Unit,
    onBackupLeft: (T) -> Unit,
    publish: () -> Unit,
) {
    val backups = mutableListOf<Pair<T, String>>()
    try {
        for ((original, name) in originals) {
            val backup = rename(original, "OpticaRip-${UUID.randomUUID()}.bak")
            backups += backup to name
        }
        publish()
    } catch (failure: Throwable) {
        // 先に新規ファイルを消す。元の名前に戻した後で同じURIを削除してはいけない。
        runCatching(discardNew).onFailure(failure::addSuppressed)
        val remaining = mutableListOf<String>()
        for ((backup, name) in backups.asReversed()) {
            runCatching { rename(backup, name) }.onFailure {
                failure.addSuppressed(it)
                remaining += "$name ($backup)"
            }
        }
        if (remaining.isNotEmpty()) throw IOException(t(R.string.err_restore, remaining.joinToString()), failure)
        throw failure
    }
    // 確定後の掃除が失敗しても、新しい出力を取り消さない。
    for ((backup, _) in backups) {
        if (!runCatching { delete(backup) }.getOrDefault(false)) {
            onBackupLeft(backup)
        }
    }
}

/** Storage Access Framework でユーザーが選んだフォルダに書き出す。 */
class SafOutputTarget(
    private val resolver: ContentResolver,
    private val treeUri: Uri,
) : OutputTarget {

    /**
     * 作ったファイル。[dir]・[writtenAs] は今の場所と名前、[finalDir]・[finalName] は確定時の場所と名前。
     * フォルダは null なら保存先の直下。
     */
    private class Created(
        var uri: Uri,
        var dir: String?,
        val writtenAs: String,
        var finalDir: String?,
        var finalName: String,
        var replace: Boolean,
    )

    private val rootId = DocumentsContract.getTreeDocumentId(treeUri)
    private val created = mutableListOf<Created>()
    /** このセッションで作ったフォルダ。 */
    private val createdDirs = mutableSetOf<String>()

    override fun exists(fileName: String): Boolean {
        val (dir, name) = split(fileName)
        val dirId = if (dir == null) rootId else findChild(rootId, dir, directory = true) ?: return false
        return findChild(dirId, name) != null
    }

    override fun create(fileName: String, mimeType: String, replace: Boolean): OutputStream {
        val (dir, fileOnly) = split(fileName)
        val replacing = replace && exists(fileName)
        // 置き換えの場合は一時名で書き、最後に差し替える（途中で失敗しても既存のファイルが残る）
        val name = if (replacing) "OpticaRip-${UUID.randomUUID()}.$TEMP_SUFFIX" else fileOnly
        val type = if (replacing) "application/octet-stream" else mimeType
        val uri = DocumentsContract.createDocument(resolver, documentUri(dirId(dir, create = true)), type, name)
            ?: throw IOException(t(R.string.err_create, name))
        created += Created(uri, dir, name, dir, fileOnly, replacing)
        val stream = resolver.openOutputStream(uri) ?: throw IOException(t(R.string.err_open_output, name))
        return BufferedOutputStream(stream, 1 shl 20)
    }

    override fun openCreated(fileName: String): InputStream {
        val (dir, name) = split(fileName)
        val file = created.singleOrNull { it.finalDir == dir && it.finalName == name }
            ?: throw IOException(t(R.string.err_not_ours, fileName))
        return resolver.openInputStream(file.uri) ?: throw IOException(t(R.string.err_cannot_open, name))
    }

    override fun rename(fileName: String, newName: String, replace: Boolean) {
        val (dir, name) = split(fileName)
        val file = created.firstOrNull { it.finalDir == dir && it.finalName == name }
            ?: throw IOException(t(R.string.err_not_ours, fileName))
        val (newDir, newFile) = split(newName)
        file.finalDir = newDir
        file.finalName = newFile
        file.replace = replace && exists(newName)
    }

    override fun commit() {
        moveFolders()
        created.forEach { file ->
            if (file.dir != file.finalDir) {
                val from = dirId(file.dir, create = false)
                val to = dirId(file.finalDir, create = true)
                file.uri = DocumentsContract.moveDocument(resolver, file.uri, documentUri(from), documentUri(to))
                    ?: throw IOException(t(R.string.err_move, file.finalName, file.finalDir ?: t(R.string.destination)))
                file.dir = file.finalDir
            }
        }
        val pending = created.filter { it.writtenAs != it.finalName }
        val originals = pending.mapNotNull { file ->
            val id = findChild(dirId(file.dir, create = false), file.finalName) ?: return@mapNotNull null
            if (!file.replace) throw IOException(t(R.string.err_rename_to, file.finalName))
            documentUri(id) to file.finalName
        }
        commitWithBackups(
            originals,
            rename = ::renameDocument,
            delete = { DocumentsContract.deleteDocument(resolver, it) },
            discardNew = ::deleteCreated,
            onBackupLeft = { Tasks.log(t(R.string.log_backup_left, it)) },
        ) {
            for (file in pending) {
                file.uri = renameDocument(file.uri, file.finalName)
                // 一部のプロバイダは競合時に勝手に連番を付ける。
                val id = findChild(dirId(file.dir, create = false), file.finalName)
                if (id != DocumentsContract.getDocumentId(file.uri)) throw IOException(t(R.string.err_rename_to, file.finalName))
            }
        }
        created.clear()
        cleanupDirectories()
    }

    private fun renameDocument(uri: Uri, name: String): Uri =
        DocumentsContract.renameDocument(resolver, uri, name) ?: throw IOException(t(R.string.err_rename_to, name))

    /**
     * このセッションで作ったフォルダの中身がすべて、まだ無い同じフォルダへ移る場合は、フォルダごと名前を変える
     * （ファイルを1つずつ移すより確実で速い）。
     */
    private fun moveFolders() {
        created.mapNotNull { it.dir }.distinct().filter { it in createdDirs }.forEach { dir ->
            val files = created.filter { it.dir == dir }
            val target = files.map { it.finalDir }.distinct().singleOrNull() ?: return@forEach
            if (target == dir || findChild(rootId, target, directory = true) != null) return@forEach
            val dirUri = documentUri(dirId(dir, create = false))
            val renamed = DocumentsContract.renameDocument(resolver, dirUri, target)
                ?: throw IOException(t(R.string.err_rename_folder, target))
            // フォルダの名前を変えると中のファイルのIDも変わるので、名前で引き直す
            val renamedId = DocumentsContract.getDocumentId(renamed)
            files.forEach { file ->
                val id = findChild(renamedId, file.writtenAs) ?: throw IOException(t(R.string.err_not_found, file.writtenAs))
                file.uri = documentUri(id)
                file.dir = target
            }
            createdDirs -= dir
            createdDirs += target
        }
    }

    override fun deleteCreated() {
        created.forEach { runCatching { DocumentsContract.deleteDocument(resolver, it.uri) } }
        created.clear()
        cleanupDirectories()
    }

    private fun cleanupDirectories() {
        createdDirs.forEach { dir ->
            runCatching { findChild(rootId, dir, directory = true)?.let { if (isEmpty(it)) delete(it) } }
        }
        createdDirs.clear()
    }

    private fun split(path: String): Pair<String?, String> {
        val slash = path.lastIndexOf('/')
        return if (slash < 0) null to path else path.substring(0, slash) to path.substring(slash + 1)
    }

    /** フォルダのドキュメントID。無ければ作る（[create] が false なら例外）。 */
    private fun dirId(dir: String?, create: Boolean): String {
        if (dir == null) return rootId
        findChild(rootId, dir, directory = true)?.let { return it }
        if (!create) throw IOException(t(R.string.err_folder_missing, dir))
        val uri = DocumentsContract.createDocument(resolver, documentUri(rootId), DocumentsContract.Document.MIME_TYPE_DIR, dir)
            ?: throw IOException(t(R.string.err_folder_create, dir))
        createdDirs += dir
        return DocumentsContract.getDocumentId(uri)
    }

    private fun documentUri(id: String) = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)

    private fun delete(id: String) = DocumentsContract.deleteDocument(resolver, documentUri(id))

    private fun isEmpty(dirId: String): Boolean {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
        return resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.count == 0 } ?: false
    }

    /** [parentId] の直下で [name] のドキュメントを探し、IDを返す。 */
    private fun findChild(parentId: String, name: String, directory: Boolean = false): String? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val isDir = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                if (cursor.getString(1) == name && isDir == directory) return cursor.getString(0)
            }
        }
        return null
    }

    companion object {
        private const val TEMP_SUFFIX = "partial"
    }
}
