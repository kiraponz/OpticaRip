package com.kira3.imageripping.drive

import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiTransport
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/**
 * 結合オフセット（ドライブの読み取りオフセット + ディスクの書き込みオフセット）をディスクから求める。
 *
 * データセクタを音声として読むと、ドライブはスクランブル解除もセクタ境界への位置合わせもしない生のバイト列を返す。
 * その中で Sync パターンが現れる位置と、ヘッダに書かれたアドレスから、音声読み取りのずれが分かる。
 * Redump の音声トラックはこのずれを補正した（データセクタの境界に揃えた）ものなので、同じだけずらせば一致する。
 */
object OffsetDetector {

    sealed interface Result {
        /**
         * @param shiftBytes 補正後の位置 i のバイト = 読み取りストリームの位置 i + shiftBytes のバイト
         */
        data class Detected(val shiftBytes: Int) : Result {
            val samples get() = shiftBytes / 4
        }

        data class Failed(val reason: String) : Result
    }

    fun detect(transport: ScsiTransport, lba: Int): Result {
        val data = try {
            transport.execute(
                Cdb.readCd(lba, 2, mainChannelFlags = 0x10, sectorType = Cdb.SECTOR_TYPE_CDDA),
                2 * RawSector.SIZE,
                30_000,
            )
        } catch (e: Exception) {
            return Result.Failed(t(R.string.offset_err_audio_read, e.message))
        }
        if (data.size < 2 * RawSector.SIZE) return Result.Failed(t(R.string.offset_err_short, data.size))
        return analyze(data, lba)
    }

    /** [data] は [lba] から音声として読んだ2セクタ分。 */
    fun analyze(data: ByteArray, lba: Int): Result {
        for (p in 0 until RawSector.SIZE) {
            if (!hasSyncAt(data, p)) continue
            val header = ByteArray(4) { (data[p + 12 + it].toInt() xor Scrambler.TABLE[it].toInt()).toByte() }
            val mode = header[3].toInt()
            val address = msfToLba(header) ?: continue
            if (mode != 1 && mode != 2) continue
            if (kotlin.math.abs(address - lba) > 10) continue
            return Result.Detected((lba - address) * RawSector.SIZE + p)
        }
        // スクランブル解除済み・位置合わせ済みで返すドライブだと、ヘッダがそのまま読める
        if (hasSyncAt(data, 0) && data[15].toInt() in 1..2) {
            return Result.Failed(t(R.string.offset_err_formatted))
        }
        return Result.Failed(t(R.string.offset_err_no_sync))
    }

    private val SYNC = byteArrayOf(0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0)

    private fun hasSyncAt(data: ByteArray, p: Int) =
        p + 16 <= data.size && (0 until 12).all { data[p + it] == SYNC[it] }

    private fun msfToLba(header: ByteArray): Int? {
        fun bcd(b: Byte): Int? {
            val v = b.toInt() and 0xFF
            val hi = v ushr 4
            val lo = v and 0x0F
            return if (hi > 9 || lo > 9) null else hi * 10 + lo
        }
        val m = bcd(header[0]) ?: return null
        val s = bcd(header[1]) ?: return null
        val f = bcd(header[2]) ?: return null
        if (s >= 60 || f >= 75) return null
        return (m * 60 + s) * 75 + f - 150
    }
}

/** ECMA-130 のスクランブラ（x^15 + x + 1、初期値1）。セクタの12バイト目以降に XOR されている。 */
object Scrambler {
    val TABLE: ByteArray = ByteArray(RawSector.SIZE - 12).also { table ->
        var register = 1
        for (i in table.indices) {
            var byte = 0
            for (bit in 0 until 8) {
                byte = byte or ((register and 1) shl bit)
                val feedback = (register xor (register ushr 1)) and 1
                register = (register ushr 1) or (feedback shl 14)
            }
            table[i] = byte.toByte()
        }
    }
}
