package com.kira3.imageripping.scsi

import com.kira3.imageripping.R
import com.kira3.imageripping.t

internal fun ByteArray.u8(offset: Int) = this[offset].toInt() and 0xFF
internal fun ByteArray.u16be(offset: Int) = (u8(offset) shl 8) or u8(offset + 1)
internal fun ByteArray.u32be(offset: Int) =
    (u8(offset) shl 24) or (u8(offset + 1) shl 16) or (u8(offset + 2) shl 8) or u8(offset + 3)

data class InquiryData(
    val peripheralType: Int,
    val vendor: String,
    val product: String,
    val revision: String,
) {
    val isOpticalDrive get() = peripheralType == 0x05

    companion object {
        fun parse(data: ByteArray): InquiryData {
            require(data.size >= 36) { t(R.string.err_inquiry_short, data.size) }
            fun ascii(from: Int, to: Int) =
                String(data, from, to - from, Charsets.US_ASCII).trim()
            return InquiryData(
                peripheralType = data.u8(0) and 0x1F,
                vendor = ascii(8, 16),
                product = ascii(16, 32),
                revision = ascii(32, 36),
            )
        }
    }
}

data class Capacity(val lastLba: Int, val blockLength: Int) {
    val sectors get() = lastLba.toLong() + 1
    val bytes get() = sectors * blockLength

    companion object {
        fun parse(data: ByteArray): Capacity {
            require(data.size >= 8) { t(R.string.err_capacity_short) }
            return Capacity(data.u32be(0), data.u32be(4))
        }
    }
}

data class TocEntry(val track: Int, val control: Int, val lba: Int) {
    val isData get() = control and 0x04 != 0
    val isLeadOut get() = track == LEAD_OUT

    companion object {
        const val LEAD_OUT = 0xAA
    }
}

data class Toc(val firstTrack: Int, val lastTrack: Int, val entries: List<TocEntry>) {
    val tracks get() = entries.filterNot { it.isLeadOut }
    val leadOut get() = entries.firstOrNull { it.isLeadOut }

    /** 各トラックの長さ（セクタ数）。次のトラック（最後はリードアウト）の開始位置との差。 */
    fun lengthOf(track: TocEntry): Int? {
        val index = entries.indexOf(track)
        val next = entries.getOrNull(index + 1) ?: return null
        return next.lba - track.lba
    }

    companion object {
        fun parse(data: ByteArray): Toc {
            require(data.size >= 4) { t(R.string.err_toc_short) }
            val dataLength = data.u16be(0) + 2
            val end = minOf(dataLength, data.size)
            val entries = (4 until end - 7 step 8).map { offset ->
                TocEntry(
                    track = data.u8(offset + 2),
                    control = data.u8(offset + 1) and 0x0F,
                    lba = data.u32be(offset + 4),
                )
            }
            return Toc(data.u8(2), data.u8(3), entries)
        }
    }
}

object Profiles {
    fun name(profile: Int) = when (profile) {
        0x0000 -> t(R.string.profile_none)
        0x0008 -> "CD-ROM"
        0x0009 -> "CD-R"
        0x000A -> "CD-RW"
        0x0010 -> "DVD-ROM"
        0x0011 -> "DVD-R"
        0x0012 -> "DVD-RAM"
        0x0013, 0x0014 -> "DVD-RW"
        0x0015, 0x0016 -> "DVD-R DL"
        0x001A -> "DVD+RW"
        0x001B -> "DVD+R"
        0x002B -> "DVD+R DL"
        0x0040 -> "BD-ROM"
        else -> t(R.string.profile_unknown, profile)
    }

    fun isCd(profile: Int) = profile in 0x0008..0x000A

    /** GET CONFIGURATION 応答ヘッダの現在のプロファイル。 */
    fun currentProfile(data: ByteArray): Int {
        require(data.size >= 8) { t(R.string.err_config_short) }
        return data.u16be(6)
    }
}

/** 2352バイトの生CDセクタ。 */
object RawSector {
    const val SIZE = 2352
    private val SYNC = byteArrayOf(0, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0)

    fun hasSync(sector: ByteArray) =
        sector.size >= SIZE && (0 until 12).all { sector[it] == SYNC[it] }

    /** ヘッダのモード（1 or 2）。Syncがなければ（音声トラックなど）null。 */
    fun mode(sector: ByteArray): Int? = if (hasSync(sector)) sector.u8(15) else null

    /** ユーザーデータ2048バイトの開始位置。Mode 1 は16、Mode 2 Form 1 はサブヘッダ分ずれて24。 */
    fun userDataOffset(sector: ByteArray): Int? = when (mode(sector)) {
        1 -> 16
        2 -> 24
        else -> null
    }

    /** ヘッダのMSFをLBAに変換する（BCD）。読んだセクタが要求したLBAと一致するかの確認用。 */
    fun headerLba(sector: ByteArray): Int? {
        if (!hasSync(sector)) return null
        fun bcd(b: Int) = (b ushr 4) * 10 + (b and 0x0F)
        val m = bcd(sector.u8(12))
        val s = bcd(sector.u8(13))
        val f = bcd(sector.u8(14))
        return (m * 60 + s) * 75 + f - 150
    }
}

data class IsoVolumeDescriptor(val volumeId: String, val systemId: String) {
    companion object {
        /** ISO9660 のプライマリボリューム記述子（通常LBA 16）。違えばnull。 */
        fun parsePrimary(sector: ByteArray, offset: Int = 0): IsoVolumeDescriptor? {
            if (sector.size < offset + 72) return null
            val magic = String(sector, offset + 1, 5, Charsets.US_ASCII)
            if (sector[offset].toInt() != 1 || magic != "CD001") return null
            return IsoVolumeDescriptor(
                systemId = String(sector, offset + 8, 32, Charsets.US_ASCII).trim(),
                volumeId = String(sector, offset + 40, 32, Charsets.US_ASCII).trim(),
            )
        }
    }
}

/** LBA を MM:SS:FF 表記（リードイン150フレームを足した絶対時間）に。 */
fun lbaToMsf(lba: Int): String {
    val abs = lba + 150
    return "%02d:%02d:%02d".format(abs / 4500, abs / 75 % 60, abs % 75)
}
