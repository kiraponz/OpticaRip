package com.kira3.imageripping.rip

import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** 吸い出しの進捗。 */
data class RipProgress(
    val label: String,
    val doneSectors: Long,
    val totalSectors: Long,
    val elapsedSeconds: Double,
    val bytesPerSecond: Double,
) {
    val fraction get() = if (totalSectors == 0L) 0.0 else minOf(1.0, doneSectors.toDouble() / totalSectors)
    val remainingSeconds get() =
        if (doneSectors == 0L) null else elapsedSeconds * maxOf(0L, totalSectors - doneSectors) / doneSectors
}

data class FileHashes(val fileName: String, val size: Long, val crc32: String, val md5: String, val sha1: String)

/** Redumpと照合できるよう CRC32 / MD5 / SHA-1 を同時に計算する。 */
class Hasher {
    private val crc = CRC32()
    private val md5 = MessageDigest.getInstance("MD5")
    private val sha1 = MessageDigest.getInstance("SHA-1")
    private var size = 0L

    fun update(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        crc.update(data, offset, length)
        md5.update(data, offset, length)
        sha1.update(data, offset, length)
        size += length
    }

    fun finish(fileName: String) = FileHashes(
        fileName = fileName,
        size = size,
        crc32 = "%08x".format(crc.value),
        md5 = md5.digest().toHex(),
        sha1 = sha1.digest().toHex(),
    )

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

/** 書き込んだ内容をそのまま [hasher] にも通す。 */
class HashingOutputStream(private val out: OutputStream, private val hasher: Hasher) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()))

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        hasher.update(if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len))
    }

    override fun flush() = out.flush()
    override fun close() = out.close()
}

/**
 * 先頭 [skip] バイトを捨て、続く [length] バイトだけを [out] に通す。
 * オフセット補正で、セクタ境界からずれた位置を切り出すのに使う。
 */
class WindowOutputStream(
    private val out: OutputStream,
    private var skip: Long,
    private val length: Long,
) : OutputStream() {
    private var written = 0L

    override fun write(b: Int) = write(byteArrayOf(b.toByte()))

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var remaining = len.toLong()
        if (skip > 0) {
            val skipped = minOf(skip, remaining)
            skip -= skipped
            offset += skipped.toInt()
            remaining -= skipped
        }
        val take = minOf(remaining, length - written).toInt()
        if (take > 0) {
            out.write(b, offset, take)
            written += take
        }
    }

    /** 足りない分（リードアウトの先など読めなかった部分）をゼロで埋める。 */
    fun padToEnd() {
        val zeros = ByteArray(64 * 1024)
        while (written < length) write(zeros, 0, minOf(zeros.size.toLong(), length - written).toInt())
    }
}

/**
 * 連続したセクタ範囲を読んでストリームに書く。
 * まとめ読みが失敗したらその範囲を1セクタずつ読み直し、それでも読めないセクタは速度を落として再試行する。
 * 最終的に読めなかったセクタはゼロで埋め、[badSectors] に記録する。
 */
class SectorCopier(
    private val sectorSize: Int,
    private val read: (lba: Int, count: Int) -> ByteArray,
    private val setSpeed: (kbps: Int) -> Unit,
    private val log: (String) -> Unit,
    private val sectorsPerRead: Int = 24,
) {
    val badSectors = mutableListOf<Int>()

    suspend fun copy(start: Int, end: Int, out: OutputStream, onSectors: (Int) -> Unit) {
        var lba = start
        while (lba < end) {
            currentCoroutineContext().ensureActive()
            val count = minOf(sectorsPerRead, end - lba)
            val data = tryRead(lba, count)
            if (data != null) {
                out.write(data)
            } else {
                for (i in 0 until count) {
                    currentCoroutineContext().ensureActive()
                    out.write(readSingle(lba + i))
                }
            }
            lba += count
            onSectors(count)
        }
    }

    /** 読めなければnull。ドライブがエラーを返した場合だけ扱い、USB通信の失敗などはそのまま投げる。 */
    private fun tryRead(lba: Int, count: Int): ByteArray? = try {
        read(lba, count).takeIf { it.size == count * sectorSize }
    } catch (e: ScsiCheckConditionException) {
        null
    }

    private fun readSingle(lba: Int): ByteArray {
        repeat(FAST_RETRIES) { tryRead(lba, 1)?.let { return it } }
        log(t(R.string.log_lba_retry, lba))
        setSpeed(SLOW_SPEED_KBPS)
        try {
            repeat(SLOW_RETRIES) { tryRead(lba, 1)?.let { log(t(R.string.log_lba_recovered, lba)); return it } }
        } finally {
            setSpeed(Cdb.SPEED_MAX)
        }
        log(t(R.string.log_lba_zero, lba))
        badSectors += lba
        return ByteArray(sectorSize)
    }

    companion object {
        const val FAST_RETRIES = 3
        const val SLOW_RETRIES = 5
        /** 4倍速。 */
        const val SLOW_SPEED_KBPS = 706
    }
}
