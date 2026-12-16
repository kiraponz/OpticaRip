package com.kira3.imageripping.usb

import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import com.kira3.imageripping.scsi.ScsiException
import com.kira3.imageripping.scsi.ScsiTransport
import com.kira3.imageripping.scsi.SenseData
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/**
 * USB Mass Storage Bulk-Only Transport。
 * CBW（31バイト）→ データフェーズ → CSW（13バイト）の順でSCSIコマンドを1つずつ実行する。
 */
class BulkOnlyTransport(
    private val pipe: BulkPipe,
    private val lun: Int = 0,
) : ScsiTransport {

    private var nextTag = 1

    /** CBWで指定した長さを超えてデバイスが送ってきた回数と、最後に超過したバイト数（診断用）。 */
    var overrunCount = 0
        private set
    var lastOverrunBytes = 0
        private set

    @Synchronized
    override fun execute(cdb: ByteArray, dataInLength: Int, timeoutMs: Int): ByteArray {
        val (status, data) = transferIn(cdb, dataInLength, timeoutMs)
        if (status == Csw.STATUS_PASSED) return data
        val opcode = cdb[0].toInt() and 0xFF
        if (status == Csw.STATUS_PHASE_ERROR) {
            resetRecovery()
            throw ScsiException(t(R.string.err_phase, opcode))
        }
        throw ScsiCheckConditionException(opcode, requestSense())
    }

    @Synchronized
    override fun executeOut(cdb: ByteArray, dataOut: ByteArray, timeoutMs: Int) {
        val status = transferOut(cdb, dataOut, timeoutMs)
        if (status == Csw.STATUS_PASSED) return
        val opcode = cdb[0].toInt() and 0xFF
        if (status == Csw.STATUS_PHASE_ERROR) {
            resetRecovery()
            throw ScsiException(t(R.string.err_phase, opcode))
        }
        throw ScsiCheckConditionException(opcode, requestSense())
    }

    private fun requestSense(): SenseData? = try {
        val (status, data) = transferIn(Cdb.requestSense(), 18, 5_000)
        if (status == Csw.STATUS_PASSED) SenseData.parse(data) else null
    } catch (e: ScsiException) {
        null
    }

    private fun transferOut(cdb: ByteArray, dataOut: ByteArray, timeoutMs: Int): Int {
        val tag = nextTag++
        val cbw = Cbw.encode(tag, dataOut.size, cdb, lun, dataIn = false)
        if (pipe.write(cbw, 0, cbw.size, timeoutMs) != cbw.size) {
            resetRecovery()
            throw ScsiException(t(R.string.err_cbw))
        }

        var sent = 0
        val writes = mutableListOf<Int>()
        val writeTimes = mutableListOf<Long>()
        while (sent < dataOut.size) {
            val chunk = minOf(pipe.maxTransferSize, dataOut.size - sent)
            val t0 = System.nanoTime()
            val n = pipe.write(dataOut, sent, chunk, timeoutMs)
            writes += n
            writeTimes += (System.nanoTime() - t0) / 1_000_000
            if (n < 0) {
                pipe.clearHaltOut()
                break
            }
            sent += n
        }

        val csw = readCsw(timeoutMs) {
            t(R.string.ctx_command, cdb[0].toInt() and 0xFF, sent, dataOut.size, writes, writeTimes)
        }
        if (csw.tag != tag) {
            resetRecovery()
            throw ScsiException(t(R.string.err_csw_tag, tag, csw.tag))
        }
        return csw.status
    }

    private fun transferIn(cdb: ByteArray, dataInLength: Int, timeoutMs: Int): Pair<Int, ByteArray> {
        val tag = nextTag++
        val cbw = Cbw.encode(tag, dataInLength, cdb, lun)
        if (pipe.write(cbw, 0, cbw.size, timeoutMs) != cbw.size) {
            resetRecovery()
            throw ScsiException(t(R.string.err_cbw))
        }

        // 受信バッファはパケットサイズの倍数にする。最後のパケットをデバイスが規定より長く送ってきても
        // オーバーフローにならず受け取れるようにするため（超過分は捨てる）
        val packet = pipe.maxPacketSize.coerceAtLeast(1)
        val bufferLength = (dataInLength + packet - 1) / packet * packet
        val data = ByteArray(bufferLength)
        var received = 0
        val reads = mutableListOf<Int>()
        val readTimes = mutableListOf<Long>()
        while (received < dataInLength) {
            val chunk = minOf(pipe.maxTransferSize, bufferLength - received)
            val t0 = System.nanoTime()
            val n = pipe.read(data, received, chunk, timeoutMs)
            reads += n
            readTimes += (System.nanoTime() - t0) / 1_000_000
            if (n < 0 && reads.count { it < 0 } == 1 && readTimes.last() < 1_000) {
                // すぐ返ってきた失敗はホスト側の一時的なもの（メモリ確保など）のことがあり、読み直せば続きが届く
                continue
            }
            if (n < 0) {
                // デバイスが要求より少ないデータで打ち切ると IN が STALL する。解除してCSWを読みに行く
                pipe.clearHaltIn()
                break
            }
            received += n
            if (n < chunk) break // ショートパケット＝データフェーズ終了
        }
        if (received > dataInLength) {
            overrunCount++
            lastOverrunBytes = received - dataInLength
            received = dataInLength
        }

        val csw = readCsw(timeoutMs) {
            t(R.string.ctx_command, 
                cdb[0].toInt() and 0xFF, received, dataInLength, reads, readTimes,
            )
        }
        if (csw.tag != tag) {
            resetRecovery()
            throw ScsiException(t(R.string.err_csw_tag, tag, csw.tag))
        }
        return csw.status to if (received == bufferLength) data else data.copyOf(received)
    }

    /**
     * CSWを読む。データフェーズが途中で失敗するとデバイスはまだデータを送ろうとしているので、
     * パケットサイズのバッファで読み、CSW以外（残りのデータ）は読み捨てて先へ進む。
     */
    private fun readCsw(timeoutMs: Int, context: () -> String): Csw {
        val buffer = ByteArray(maxOf(Csw.SIZE, pipe.maxPacketSize))
        val results = mutableListOf<Int>()
        var failures = 0
        var drained = 0
        while (failures < 2 && drained < MAX_DRAIN_READS) {
            val n = pipe.read(buffer, 0, buffer.size, timeoutMs)
            results += n
            when {
                n == Csw.SIZE -> Csw.parse(buffer)?.let { return it } ?: drained++
                n < 0 -> {
                    failures++
                    pipe.clearHaltIn()
                }
                else -> drained++
            }
        }
        resetRecovery()
        val summary = if (results.size > 6) results.take(3) + "…" + results.takeLast(3) else results
        throw ScsiException(t(R.string.err_csw_recv, context(), summary))
    }

    /** BOT仕様 5.3.4 の Reset Recovery。 */
    private fun resetRecovery() {
        pipe.resetDevice()
        pipe.clearHaltIn()
        pipe.clearHaltOut()
    }
}

/** CSW待ちで読み捨てる残りデータの上限（パケット数）。最大転送の64KBを十分に超える数。 */
private const val MAX_DRAIN_READS = 256

internal object Cbw {
    const val SIZE = 31
    private const val SIGNATURE = 0x43425355

    fun encode(tag: Int, dataInLength: Int, cdb: ByteArray, lun: Int, dataIn: Boolean = true): ByteArray {
        require(cdb.size in 1..16) { t(R.string.err_cdb_len, cdb.size) }
        return ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(SIGNATURE)
            putInt(tag)
            putInt(dataInLength)
            put(if (dataIn && dataInLength > 0) 0x80.toByte() else 0) // 方向: Device→Host (0x80) / Host→Device (0x00)
            put(lun.toByte())
            put(cdb.size.toByte())
            put(cdb)
        }.array()
    }
}

internal data class Csw(val tag: Int, val residue: Int, val status: Int) {
    companion object {
        const val SIZE = 13
        const val STATUS_PASSED = 0
        const val STATUS_FAILED = 1
        const val STATUS_PHASE_ERROR = 2
        private const val SIGNATURE = 0x53425355

        fun parse(bytes: ByteArray): Csw? {
            val buffer = ByteBuffer.wrap(bytes, 0, SIZE).order(ByteOrder.LITTLE_ENDIAN)
            if (buffer.getInt() != SIGNATURE) return null
            return Csw(buffer.getInt(), buffer.getInt(), buffer.get().toInt() and 0xFF)
        }
    }
}
