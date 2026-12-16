package com.kira3.imageripping.drive

import com.kira3.imageripping.scsi.InquiryData
import java.io.File

/** GD-ROM の1トラック分の範囲（LD / HD 共通）。[endLba] は終端セクタ（含む）。 */
data class GdTrackInfo(
    val number: Int,
    val control: Int,
    val startLba: Int,
    val endLba: Int,
) {
    val isData: Boolean get() = (control and 4) != 0
    val sectors: Int get() = endLba - startLba + 1
    val gdiControl: Int get() = if (isData) 4 else 0
    val gdiFileName: String get() = "track%02d.%s".format(number, if (isData) "bin" else "raw")
}

/** GD-ROM フルディスク吸い出しの結果（一時ディレクトリに GDI 形式のトラックを書き出した状態）。 */
data class GdRipOutcome(
    val tracks: List<GdTrackInfo>,
    val missingOuterSectors: List<Int>,
    val maxBatch: Int,
)

/**
 * Dreamcast GD-ROM を吸い出せる光学ドライブ向けのドライバ抽象。
 * 現時点では HL-DT-ST DVDRAM GT40N (FW 1.00) のみを実装し、将来の他ドライブ追加に備える。
 */
interface GdRomDriver {
    val displayName: String

    /** 診断画面向け：リードオンリーで GD-ROM 制御コマンドの疎通を調べる。 */
    fun probeSupport(log: (String) -> Unit): Boolean

    /**
     * LD + HD 全域を [outDir] に GDI トラック群（`track01.bin`, `track02.raw`, `track03.bin`...）と
     * `disc.gdi` として吸い出す。
     */
    suspend fun ripFullDisc(
        outDir: File,
        log: (String) -> Unit,
        onProgress: (label: String, doneSectors: Long, totalSectors: Long) -> Unit,
    ): GdRipOutcome

    /** Redump 変換用：LD Track 2 を INDEX 00 込みで再読する（2回一致検証）。 */
    suspend fun readLdTrack2WithPregap(startLba: Int, endLba: Int, log: (String) -> Unit): ByteArray

    /** Redump 変換用：HD 領域の指定範囲 `[startLba, endExcl)` を再読する。 */
    suspend fun readHdRange(startLba: Int, endExcl: Int, dataMode: Boolean, log: (String) -> Unit): ByteArray
}

object GdRomDrivers {
    fun match(inquiry: InquiryData, drive: OpticalDrive): GdRomDriver? {
        if (Gt40nGdRomDriver.matches(inquiry)) return Gt40nGdRomDriver(drive)
        return null
    }
}
