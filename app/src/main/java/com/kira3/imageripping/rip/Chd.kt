package com.kira3.imageripping.rip

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.Deflater
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** CHD の hunk を圧縮する方式。 */
interface HunkCodec : Closeable {
    /** ヘッダに書く4文字のコード（"zlib" や "cdzl"）。 */
    val tag: String

    /** [hunk] を圧縮して返す。[hunk] 以上の大きさになるときは、無圧縮で格納される。 */
    fun compress(hunk: ByteArray): ByteArray

    override fun close() {}
}

/** CHD のメタデータ1件。[checksum] が true のものは全体のSHA-1に含まれる。 */
class ChdMetadata(val tag: String, val data: ByteArray, val checksum: Boolean = true)

/** CRC-16/CCITT（多項式 0x1021、初期値 0xFFFF）。CHD の hunk とマップの検査に使う。 */
object Crc16 {
    private val table = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x1021 else c shl 1 }
        c and 0xFFFF
    }

    fun of(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = ((crc shl 8) and 0xFFFF) xor table[((crc ushr 8) xor (data[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }
}

/** zlib の生ストリーム（ヘッダなし）に圧縮する。CHD の zlib 系コーデックはこの形式。 */
class RawDeflater : Closeable {
    private val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
    private val buffer = ByteArray(64 * 1024)

    fun deflate(input: ByteArray, offset: Int, length: Int): ByteArray {
        deflater.reset()
        deflater.setInput(input, offset, length)
        deflater.finish()
        val out = ByteArrayOutputStream(length / 2 + 64)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    }

    override fun close() = deflater.end()
}

/** DVD などの汎用データ用。hunk をそのまま zlib で圧縮する。 */
class ZlibCodec : HunkCodec {
    private val deflater = RawDeflater()
    override val tag get() = "zlib"
    override fun compress(hunk: ByteArray) = deflater.deflate(hunk, 0, hunk.size)
    override fun close() = deflater.close()
}

/** CDの変換で何が起きたかの集計。 */
class CdStats {
    /** 同期バイトとECCを省いたフレーム数。 */
    var eccFrames = 0L
}

/**
 * CD用の zlib（"cdzl"）。hunk は2448バイトのフレーム（本体2352 + サブコード96）の並びで、
 * 本体とサブコードをそれぞれまとめて圧縮する。
 * 同期バイトとECCが正しいフレームは、それらを0にして（読むときに計算し直せるので）圧縮する。
 *
 * 形式: ECC復元のビット（(フレーム数+7)/8 バイト）、本体の圧縮長（2バイト）、本体の圧縮データ、サブコードの圧縮データ。
 */
class CdZlibCodec(private val framesPerHunk: Int, private val stats: CdStats = CdStats()) : HunkCodec {
    private val deflater = RawDeflater()
    private val main = ByteArray(framesPerHunk * MAIN)
    private val sub = ByteArray(framesPerHunk * SUB)
    override val tag get() = "cdzl"

    override fun compress(hunk: ByteArray): ByteArray {
        val eccBytes = (framesPerHunk + 7) / 8
        val out = ByteArray(eccBytes)
        for (i in 0 until framesPerHunk) {
            System.arraycopy(hunk, i * FRAME, main, i * MAIN, MAIN)
            System.arraycopy(hunk, i * FRAME + MAIN, sub, i * SUB, SUB)
            if (CdEcc.hasSync(main, i * MAIN) && CdEcc.verify(main, i * MAIN)) {
                CdEcc.strip(main, i * MAIN)
                out[i / 8] = (out[i / 8].toInt() or (1 shl (i % 8))).toByte()
                stats.eccFrames++
            }
        }
        val base = deflater.deflate(main, 0, main.size)
        val subcode = deflater.deflate(sub, 0, sub.size)
        // 本体の圧縮長は2バイトに収まらなければ書けない。無圧縮で格納させる
        if (base.size > 0xFFFF) return hunk
        val packed = out.copyOf(eccBytes + 2 + base.size + subcode.size)
        packed[eccBytes] = (base.size ushr 8).toByte()
        packed[eccBytes + 1] = base.size.toByte()
        System.arraycopy(base, 0, packed, eccBytes + 2, base.size)
        System.arraycopy(subcode, 0, packed, eccBytes + 2 + base.size, subcode.size)
        return packed
    }

    override fun close() = deflater.close()

    companion object {
        const val MAIN = 2352
        const val SUB = 96
        const val FRAME = MAIN + SUB
    }
}

/**
 * CHD v5 を書く。書き込んだデータを hunk に区切って圧縮し、圧縮後のデータは一時ファイルに置く。
 * [finish] でヘッダ・メタデータ・圧縮データ・マップを順に [OutputStream] へ書き出す
 * （ヘッダにはデータ全体のハッシュが要るので、先頭へ戻って書き直せない出力先のためにこうしている）。
 *
 * 親CHD・自己参照・マップの圧縮率の最適化はしない。hunk の種類は「コーデックで圧縮」か「無圧縮」だけ。
 */
class ChdWriter(
    private val dataFile: File,
    private val hunkBytes: Int,
    private val unitBytes: Int,
    private val codec: HunkCodec,
) : Closeable {
    private val data = BufferedOutputStream(FileOutputStream(dataFile), 1 shl 20)
    private val hunk = ByteArray(hunkBytes)
    private var filled = 0
    private val rawSha1 = MessageDigest.getInstance("SHA-1")
    private var logicalBytes = 0L
    private var lengths = IntArray(4096)
    private var crcs = IntArray(4096)
    private var hunkCount = 0
    private var dataBytes = 0L
    private var maxLength = 0

    init {
        require(hunkBytes > 0 && hunkBytes % unitBytes == 0) { t(R.string.err_hunk_size) }
    }

    fun write(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size) {
        rawSha1.update(buffer, offset, length)
        logicalBytes += length
        var pos = offset
        var left = length
        while (left > 0) {
            val n = minOf(left, hunkBytes - filled)
            System.arraycopy(buffer, pos, hunk, filled, n)
            filled += n
            pos += n
            left -= n
            if (filled == hunkBytes) flushHunk()
        }
    }

    private fun flushHunk() {
        val crc = Crc16.of(hunk)
        val packed = codec.compress(hunk)
        val uncompressed = packed.size >= hunkBytes
        val length = if (uncompressed) hunkBytes else packed.size
        data.write(if (uncompressed) hunk else packed, 0, length)
        if (hunkCount == lengths.size) {
            lengths = lengths.copyOf(hunkCount * 2)
            crcs = crcs.copyOf(hunkCount * 2)
        }
        lengths[hunkCount] = length
        crcs[hunkCount] = crc
        hunkCount++
        dataBytes += length
        maxLength = maxOf(maxLength, length)
        filled = 0
    }

    /** 書いた内容を CHD として [out] に書き出す。呼び出し後はこのオブジェクトを使えない。 */
    fun finish(metadata: List<ChdMetadata>, out: OutputStream, onSize: (Long) -> Unit = {}) {
        if (filled > 0) {
            hunk.fill(0, filled, hunkBytes)
            flushHunk()
        }
        data.close()
        require(hunkCount > 0) { t(R.string.err_no_data) }

        val metaSize = metadata.sumOf { (METADATA_HEADER + it.data.size).toLong() }
        val firstOffset = HEADER_SIZE + metaSize
        val mapOffset = firstOffset + dataBytes
        val rawDigest = rawSha1.digest()
        val compressedMap = map(firstOffset)
        onSize(mapOffset + compressedMap.size)

        out.write(header(rawDigest, overallDigest(rawDigest, metadata), mapOffset, if (metadata.isEmpty()) 0 else HEADER_SIZE.toLong()))
        var next = HEADER_SIZE.toLong()
        metadata.forEachIndexed { i, entry ->
            next += METADATA_HEADER + entry.data.size
            val buffer = ByteBuffer.allocate(METADATA_HEADER)
            buffer.put(entry.tag.toByteArray(Charsets.US_ASCII))
            buffer.putInt((if (entry.checksum) 1 shl 24 else 0) or entry.data.size)
            buffer.putLong(if (i == metadata.lastIndex) 0 else next)
            out.write(buffer.array())
            out.write(entry.data)
        }
        FileInputStream(dataFile).use { it.copyTo(out, 1 shl 20) }
        out.write(compressedMap)
    }

    private fun header(rawDigest: ByteArray, overallDigest: ByteArray, mapOffset: Long, metaOffset: Long): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_SIZE)
        buffer.put("MComprHD".toByteArray(Charsets.US_ASCII))
        buffer.putInt(HEADER_SIZE)
        buffer.putInt(5)
        buffer.put(codec.tag.toByteArray(Charsets.US_ASCII))
        repeat(3) { buffer.putInt(0) }
        buffer.putLong(logicalBytes)
        buffer.putLong(mapOffset)
        buffer.putLong(metaOffset)
        buffer.putInt(hunkBytes)
        buffer.putInt(unitBytes)
        buffer.put(rawDigest)
        buffer.put(overallDigest)
        buffer.put(ByteArray(20)) // 親なし
        return buffer.array()
    }

    /** 全体のSHA-1: 生データのSHA-1に、チェックサム付きメタデータの（タグ + SHA-1）を並べ替えて続けたもの。 */
    private fun overallDigest(rawDigest: ByteArray, metadata: List<ChdMetadata>): ByteArray {
        val hashes = metadata.filter { it.checksum }.map {
            ByteBuffer.allocate(24)
                .put(it.tag.toByteArray(Charsets.US_ASCII))
                .put(MessageDigest.getInstance("SHA-1").digest(it.data))
                .array()
        }.sortedWith { a, b ->
            var order = 0
            for (i in a.indices) {
                order = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (order != 0) break
            }
            order
        }
        val sha1 = MessageDigest.getInstance("SHA-1")
        sha1.update(rawDigest)
        hashes.forEach(sha1::update)
        return sha1.digest()
    }

    /**
     * 圧縮マップ（16バイトのヘッダ + ビット列）。ビット列は、まず16個のシンボルをすべて4ビットとした
     * ハフマン木、次に hunk ごとの種類（4ビット = シンボルの値そのもの）、最後に hunk ごとの長さとCRCが続く。
     */
    private fun map(firstOffset: Long): ByteArray {
        val lengthBits = 32 - Integer.numberOfLeadingZeros(maxLength)
        val raw = ByteBuffer.allocate(12 * hunkCount)
        val bits = BitWriter()
        repeat(16) { bits.write(4, 4) } // 4 = 各シンボルの符号長。1 は繰り返しの印なので使わない
        val types = IntArray(hunkCount) { if (lengths[it] == hunkBytes) TYPE_NONE else TYPE_CODEC }
        types.forEach { bits.write(4, it) }
        var offset = firstOffset
        for (i in 0 until hunkCount) {
            if (types[i] == TYPE_CODEC) bits.write(lengthBits, lengths[i])
            bits.write(16, crcs[i])
            raw.put(types[i].toByte())
            raw.put((lengths[i] ushr 16).toByte()).put((lengths[i] ushr 8).toByte()).put(lengths[i].toByte())
            for (shift in 40 downTo 0 step 8) raw.put((offset ushr shift).toByte())
            raw.putShort(crcs[i].toShort())
            offset += lengths[i]
        }
        val body = bits.finish()
        val header = ByteBuffer.allocate(16)
        header.putInt(body.size)
        for (shift in 40 downTo 0 step 8) header.put((firstOffset ushr shift).toByte())
        header.putShort(Crc16.of(raw.array()).toShort())
        header.put(lengthBits.toByte()).put(0).put(0).put(0) // 自己参照・親のビット数は使わない
        return header.array() + body
    }

    override fun close() {
        data.close()
        codec.close()
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var acc = 0L
        private var count = 0

        /** 上位ビットから順に、[value] の下位 [bits] ビットを書く。 */
        fun write(bits: Int, value: Int) {
            acc = (acc shl bits) or (value.toLong() and ((1L shl bits) - 1))
            count += bits
            while (count >= 8) {
                out.write(((acc ushr (count - 8)) and 0xFF).toInt())
                count -= 8
            }
            acc = acc and ((1L shl count) - 1)
        }

        fun finish(): ByteArray {
            if (count > 0) out.write(((acc shl (8 - count)) and 0xFF).toInt())
            count = 0
            return out.toByteArray()
        }
    }

    companion object {
        const val HEADER_SIZE = 124
        const val METADATA_HEADER = 16
        private const val TYPE_CODEC = 0
        private const val TYPE_NONE = 4
    }
}
