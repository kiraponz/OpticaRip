package com.kira3.imageripping.rip

import com.kira3.imageripping.scsi.Toc
import com.kira3.imageripping.R
import com.kira3.imageripping.t

/**
 * BINファイル1つ分のトラック。Redumpの形式に合わせ、2トラック目以降のファイルは
 * プリギャップ（INDEX 00）から始まり、前のトラックのファイルはその直前で終わる。
 */
data class TrackLayout(
    val number: Int,
    val isAudio: Boolean,
    /** データトラックのモード（1 or 2）。音声ならnull。 */
    val mode: Int?,
    /** ファイルの先頭LBA（INDEX 00、プリギャップがなければINDEX 01と同じ）。 */
    val fileStart: Int,
    /** INDEX 01（TOCに載っている開始位置）。 */
    val index01: Int,
    /** ファイルの終端LBA（この値は含まない）。 */
    val end: Int,
) {
    val pregap get() = index01 - fileStart
    val sectors get() = end - fileStart
    val cueType get() = if (isAudio) "AUDIO" else "MODE$mode/2352"
}

data class DiscLayout(val tracks: List<TrackLayout>) {
    val totalSectors get() = tracks.sumOf { it.sectors.toLong() }

    companion object {
        /**
         * @param pregaps トラック番号 → プリギャップのセクタ数（なければ0）
         * @param modes データトラックのトラック番号 → モード
         */
        fun build(toc: Toc, pregaps: Map<Int, Int>, modes: Map<Int, Int>): DiscLayout {
            val tracks = toc.tracks
            val leadOut = requireNotNull(toc.leadOut) { t(R.string.err_no_leadout) }.lba
            val starts = tracks.mapIndexed { i, track ->
                if (i == 0) track.lba else track.lba - (pregaps[track.track] ?: 0)
            }
            return DiscLayout(tracks.mapIndexed { i, track ->
                TrackLayout(
                    number = track.track,
                    isAudio = !track.isData,
                    mode = if (track.isData) modes[track.track] ?: 1 else null,
                    fileStart = starts[i],
                    index01 = track.lba,
                    end = starts.getOrNull(i + 1) ?: leadOut,
                )
            })
        }
    }
}

/** 整形済みサブチャネルQ（READ CD のサブチャネル選択 010b、16バイト）。 */
data class SubQ(val adr: Int, val track: Int, val index: Int, val absoluteLba: Int) {
    companion object {
        private fun bcd(b: Byte): Int {
            val v = b.toInt() and 0xFF
            return (v ushr 4) * 10 + (v and 0x0F)
        }

        fun parse(q: ByteArray, offset: Int = 0): SubQ {
            val m = bcd(q[offset + 7])
            val s = bcd(q[offset + 8])
            val f = bcd(q[offset + 9])
            return SubQ(
                adr = q[offset].toInt() and 0x0F,
                track = bcd(q[offset + 1]),
                index = bcd(q[offset + 2]),
                absoluteLba = (m * 60 + s) * 75 + f - 150,
            )
        }
    }
}

object Pregap {
    /** INDEX 01 の手前をどれだけ遡って調べるか（4秒）。 */
    const val PROBE_SECTORS = 300

    /**
     * サブチャネルQから、トラック [track] の INDEX 00 の開始位置を求めてプリギャップ長を返す。
     * Qの位置はドライブによって要求セクタから数フレームずれるので、Q自身に書かれた絶対アドレスを使う。
     * 読めたQの中に該当フレームがなければnull。
     */
    fun detect(track: Int, index01: Int, frames: List<SubQ>): Int? {
        val pregapAddresses = frames
            .filter { it.adr == 1 && it.track == track && it.index == 0 }
            .map { it.absoluteLba }
            .filter { it in (index01 - PROBE_SECTORS) until index01 }
            .toSet()
        if (pregapAddresses.isEmpty()) return null
        // INDEX 01 の直前から連続している範囲だけを採用する（Qの読み違いで飛び地が混ざるのを防ぐ）
        var start = index01
        var missing = 0
        var lba = index01 - 1
        while (lba >= index01 - PROBE_SECTORS && missing <= 2) {
            if (lba in pregapAddresses) {
                start = lba
                missing = 0
            } else {
                missing++
            }
            lba--
        }
        return index01 - start
    }

    /** Qが読めなかったときの推定。データ→音声の切り替わりは2秒が標準。 */
    fun fallback(previousIsData: Boolean, isAudio: Boolean) =
        if (previousIsData && isAudio) 150 else 0
}

object CueSheet {
    /** CUEの FILE 行に書かれたファイル名を順に返す。 */
    fun referencedFiles(cue: String): List<String> = cue.removePrefix("\uFEFF").lineSequence().mapNotNull { line ->
        FILE_LINE.find(line.trim())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
    }.toList()

    private val FILE_LINE = Regex("""^FILE\s+(?:"([^"]*)"|(\S+))\s+\S+$""", RegexOption.IGNORE_CASE)

    fun trackFileName(name: String, track: Int, trackCount: Int): String = when {
        trackCount == 1 -> "$name.bin"
        trackCount >= 10 -> "$name (Track %02d).bin".format(track)
        else -> "$name (Track $track).bin"
    }

    fun build(name: String, layout: DiscLayout): String = buildString {
        val count = layout.tracks.size
        layout.tracks.forEach { track ->
            append("FILE \"${trackFileName(name, track.number, count)}\" BINARY\r\n")
            append("  TRACK %02d %s\r\n".format(track.number, track.cueType))
            if (track.pregap > 0) append("    INDEX 00 00:00:00\r\n")
            append("    INDEX 01 ${msf(track.pregap)}\r\n")
        }
    }

    /** ファイル内の相対位置を MM:SS:FF に（CUEは75フレーム/秒）。 */
    fun msf(frames: Int) = "%02d:%02d:%02d".format(frames / 4500, frames / 75 % 60, frames % 75)
}
