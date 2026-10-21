package com.kira3.imageripping.rip

import java.io.ByteArrayOutputStream

/** 生のサブチャネル（P-W 96バイト）から Q を取り出し、CRCを確かめる。 */
object RawSubQ {
    const val SIZE = 96

    /** 96バイトの各バイトの bit 6 が Q。12バイト（データ10 + CRC 2）を返す。 */
    fun extract(raw: ByteArray, offset: Int = 0): ByteArray {
        val q = ByteArray(12)
        for (i in 0 until 96) {
            if (raw[offset + i].toInt() and 0x40 != 0) {
                q[i / 8] = (q[i / 8].toInt() or (0x80 ushr (i % 8))).toByte()
            }
        }
        return q
    }

    /** Q の CRC（CRC-16-CCITT、ビット反転して格納）。 */
    fun crc(q: ByteArray): Int {
        var crc = 0
        for (i in 0 until 10) {
            crc = crc xor ((q[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
        }
        return crc.inv() and 0xFFFF
    }

    fun crcValid(q: ByteArray) = crc(q) == ((q[10].toInt() and 0xFF) shl 8 or (q[11].toInt() and 0xFF))

    /** ADR 1（位置情報）の Q が示す絶対アドレスのLBA。それ以外は null。 */
    fun positionLba(q: ByteArray): Int? = if (q[0].toInt() and 0x0F == 1) SubQ.parse(q).absoluteLba else null
}

/**
 * サブチャネル Q を意図的に壊したセクタ（PS1 の LibCrypt など）を探す。
 *
 * 吸い出し中に読んだ Q のうち CRC が合わないものを候補にし、あとで読み直しても同じ内容なら保護と判断する
 * （読み取りの誤りなら読み直すと正しい Q が返る）。ドライブによっては Q が数フレームずれて返るので、
 * 位置は同じ読み取りの中の正しい Q から求める。
 */
class SubchannelScanner {
    /** 候補。[lba] は壊れた Q があるセクタの位置。 */
    data class Suspect(val lba: Int, val q: ByteArray)

    private val suspects = linkedMapOf<Int, Suspect>()
    val suspectCount get() = suspects.size

    /**
     * [start] から [count] セクタ分の、P-W（96バイト）の並びを調べる。
     * @param stride 1セクタ分のバイト数、@param subOffset その中でP-Wが始まる位置
     */
    fun feed(start: Int, count: Int, data: ByteArray, stride: Int, subOffset: Int) {
        val qs = (0 until count).map { RawSubQ.extract(data, it * stride + subOffset) }
        val shift = shiftOf(start, qs)
        qs.forEachIndexed { i, q ->
            if (!RawSubQ.crcValid(q)) {
                val lba = start + i + shift
                suspects.putIfAbsent(lba, Suspect(lba, q))
            }
        }
    }

    /**
     * 候補を読み直して確かめ、保護と判断したものを位置順に返す。
     * @param readSub [lba] から [count] セクタ分の P-W（96バイトずつ）を返す
     */
    fun confirm(readSub: (lba: Int, count: Int) -> ByteArray?, rereads: Int = REREADS): List<Suspect> =
        suspects.values.filter { suspect ->
            (0 until rereads).all {
                val start = suspect.lba - WINDOW
                val data = readSub(start, WINDOW * 2 + 1) ?: return@all false
                val count = data.size / RawSubQ.SIZE
                val qs = (0 until count).map { i -> RawSubQ.extract(data, i * RawSubQ.SIZE) }
                // ずれを補正した位置に、まったく同じ壊れた Q があるか
                val at = suspect.lba - start - shiftOf(start, qs)
                qs.getOrNull(at)?.contentEquals(suspect.q) == true
            }
        }.sortedBy { it.lba }

    /** 正しい Q が示す位置と、読んだ位置の差（最も多いもの）。正しい Q がなければ 0。 */
    private fun shiftOf(start: Int, qs: List<ByteArray>): Int =
        qs.mapIndexedNotNull { i, q -> if (RawSubQ.crcValid(q)) RawSubQ.positionLba(q)?.minus(start + i) else null }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: 0

    companion object {
        const val REREADS = 3
        /** 読み直すときに前後何セクタ分を一緒に読むか（Q のずれを吸収するため）。 */
        const val WINDOW = 4
    }
}

/** SBIファイル（PSXエミュレータが LibCrypt の再現に使う、壊れた Q の一覧）。 */
object SbiFile {
    /** "SBI\0" に続き、絶対MSF（BCD 3バイト）、種別 0x01、Q の先頭10バイトを並べる。 */
    fun build(sectors: List<SubchannelScanner.Suspect>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('S'.code.toByte(), 'B'.code.toByte(), 'I'.code.toByte(), 0))
        sectors.forEach { s ->
            out.write(msfBcd(s.lba))
            out.write(0x01)
            out.write(s.q, 0, 10)
        }
        return out.toByteArray()
    }

    fun msfBcd(lba: Int): ByteArray {
        val a = lba + 150
        return byteArrayOf(bcd(a / 75 / 60), bcd(a / 75 % 60), bcd(a % 75))
    }

    fun msfText(lba: Int): String {
        val a = lba + 150
        return "%02d:%02d:%02d".format(a / 75 / 60, a / 75 % 60, a % 75)
    }

    private fun bcd(v: Int) = ((v / 10) shl 4 or (v % 10)).toByte()
}
