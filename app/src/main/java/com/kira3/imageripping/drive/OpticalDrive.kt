package com.kira3.imageripping.drive

import com.kira3.imageripping.scsi.Capacity
import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.InquiryData
import com.kira3.imageripping.scsi.Profiles
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import com.kira3.imageripping.scsi.ScsiTransport
import com.kira3.imageripping.scsi.SenseData
import com.kira3.imageripping.scsi.Toc
import kotlinx.coroutines.delay
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/** MMCコマンドを意味のある単位で呼べるようにした光学ドライブ。 */
class OpticalDrive(val transport: ScsiTransport) {

    fun inquiry() = InquiryData.parse(transport.execute(Cdb.inquiry(), 96))

    fun readCapacity() = Capacity.parse(transport.execute(Cdb.readCapacity(), 8))

    fun readToc() = Toc.parse(transport.execute(Cdb.readToc(), 804))

    fun currentProfile() = Profiles.currentProfile(transport.execute(Cdb.getConfiguration(), 8))

    fun read2048(lba: Int, blocks: Int = 1): ByteArray =
        transport.execute(Cdb.read10(lba, blocks), blocks * 2048, timeoutMs = 30_000)

    fun readRaw(lba: Int, blocks: Int = 1): ByteArray =
        transport.execute(Cdb.readCd(lba, blocks), blocks * RawSector.SIZE, timeoutMs = 30_000)

    /** 2352バイトの生セクタ + 整形済みサブチャネルQ（16バイト）を1セクタずつ並べて返す。 */
    fun readRawWithQ(lba: Int, blocks: Int = 1): ByteArray =
        transport.execute(
            Cdb.readCd(lba, blocks, subChannel = 0x02),
            blocks * RAW_WITH_Q_SIZE,
            timeoutMs = 30_000,
        )

    /** 2352バイトの生セクタ + 生のサブチャネル P-W（96バイト）を1セクタずつ並べて返す。 */
    fun readRawWithSub(lba: Int, blocks: Int = 1): ByteArray =
        transport.execute(
            Cdb.readCd(lba, blocks, subChannel = 0x01),
            blocks * RAW_WITH_SUB_SIZE,
            timeoutMs = 30_000,
        )

    /** CDのデータセクタからユーザーデータ2048バイトを取り出す。Mode 2 でも読めるよう生読みを使う。 */
    fun readUserData(lba: Int): ByteArray {
        val sector = readRaw(lba)
        val offset = RawSector.userDataOffset(sector)
            ?: throw IllegalStateException(t(R.string.err_not_data_sector, lba))
        return sector.copyOfRange(offset, offset + 2048)
    }

    /** 読み取り速度を変える（kB/s、[Cdb.SPEED_MAX] で最高速）。非対応のドライブもあるので失敗は無視する。 */
    fun setSpeed(readKBps: Int) {
        runCatching { transport.execute(Cdb.setCdSpeed(readKBps)) }
    }

    /**
     * ディスクが読める状態になるまで TEST UNIT READY を繰り返す。
     * 接続直後やディスク交換直後は UNIT ATTENTION が返るのが普通なので、それは読み捨てる。
     */
    suspend fun waitUntilReady(timeoutMs: Long = 30_000, onStatus: (SenseData) -> Unit = {}): ReadyState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                transport.execute(Cdb.testUnitReady())
                return ReadyState.READY
            } catch (e: ScsiCheckConditionException) {
                val sense = e.sense
                if (sense != null) onStatus(sense)
                if (sense?.isNoMedium == true) return ReadyState.NO_MEDIUM
                if (System.currentTimeMillis() > deadline) return ReadyState.TIMEOUT
            }
            delay(500)
        }
    }

    enum class ReadyState { READY, NO_MEDIUM, TIMEOUT }

    companion object {
        const val RAW_WITH_Q_SIZE = RawSector.SIZE + 16
        const val RAW_WITH_SUB_SIZE = RawSector.SIZE + 96
    }
}
