package com.kira3.imageripping.scsi

import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** SCSIコマンドを1つ送って結果を受け取るための抽象。USB以外の経路に差し替えられるようにしておく。 */
interface ScsiTransport {
    /**
     * [cdb] を送信し、最大 [dataInLength] バイトを受信する（0ならデータフェーズなし）。
     * コマンドがCHECK CONDITIONで終わった場合は [ScsiCheckConditionException] を投げる。
     */
    fun execute(cdb: ByteArray, dataInLength: Int = 0, timeoutMs: Int = DEFAULT_TIMEOUT_MS): ByteArray

    /**
     * [cdb] と [dataOut]（ホスト→デバイス）を送信する。
     * コマンドがCHECK CONDITIONで終わった場合は [ScsiCheckConditionException] を投げる。
     */
    fun executeOut(cdb: ByteArray, dataOut: ByteArray, timeoutMs: Int = DEFAULT_TIMEOUT_MS) {
        throw UnsupportedOperationException("Data-Out not supported")
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 20_000
    }
}

/** Fixed format のセンスデータ（REQUEST SENSE の応答）。 */
data class SenseData(val key: Int, val asc: Int, val ascq: Int) {
    val isNoMedium get() = key == 0x02 && asc == 0x3A
    val isBecomingReady get() = key == 0x02 && asc == 0x04 && ascq == 0x01
    val isUnitAttention get() = key == 0x06

    override fun toString() =
        "SK=%X ASC=%02X ASCQ=%02X (%s)".format(key, asc, ascq, describe())

    private fun describe(): String = when {
        isNoMedium -> t(R.string.sense_no_medium)
        isBecomingReady -> t(R.string.sense_becoming_ready)
        key == 0x06 && asc == 0x28 -> t(R.string.sense_medium_changed)
        key == 0x06 && asc == 0x29 -> t(R.string.sense_reset)
        key == 0x05 && asc == 0x20 -> t(R.string.sense_unsupported_cmd)
        key == 0x05 && asc == 0x24 -> t(R.string.sense_bad_cdb)
        key == 0x05 && asc == 0x64 -> t(R.string.sense_bad_mode)
        key == 0x03 -> t(R.string.sense_medium_error)
        key == 0x04 -> t(R.string.sense_hw_error)
        else -> SENSE_KEY_NAMES.getOrElse(key) { t(R.string.unknown_value) }
    }

    companion object {
        private val SENSE_KEY_NAMES = listOf(
            "NO SENSE", "RECOVERED ERROR", "NOT READY", "MEDIUM ERROR",
            "HARDWARE ERROR", "ILLEGAL REQUEST", "UNIT ATTENTION", "DATA PROTECT",
            "BLANK CHECK", "VENDOR SPECIFIC", "COPY ABORTED", "ABORTED COMMAND",
        )

        fun parse(data: ByteArray): SenseData? {
            if (data.size < 14) return null
            val responseCode = data[0].toInt() and 0x7F
            if (responseCode != 0x70 && responseCode != 0x71) return null
            return SenseData(
                key = data[2].toInt() and 0x0F,
                asc = data[12].toInt() and 0xFF,
                ascq = data[13].toInt() and 0xFF,
            )
        }
    }
}

open class ScsiException(message: String) : Exception(message)

class ScsiCheckConditionException(val opcode: Int, val sense: SenseData?) :
    ScsiException(t(R.string.err_command_failed, opcode, sense ?: t(R.string.sense_unavailable)))
