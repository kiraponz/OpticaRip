package com.kira3.imageripping.drive

import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.IsoVolumeDescriptor
import com.kira3.imageripping.scsi.Profiles
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiTransport
import com.kira3.imageripping.scsi.Toc
import com.kira3.imageripping.scsi.lbaToMsf
import com.kira3.imageripping.usb.BulkOnlyTransport

/**
 * PoC用の診断。ドライブとディスクについて分かることを順に調べてログに出す。
 * 1ステップが失敗しても、続けられるものは続ける。
 */
class Diagnostics(
    private val transport: ScsiTransport,
    private val log: (String) -> Unit,
) {
    private val drive = OpticalDrive(transport)

    suspend fun run() {
        section("ドライブ情報 (INQUIRY)")
        val inquiry = step { drive.inquiry() } ?: return
        log("ベンダー: ${inquiry.vendor}")
        log("製品名  : ${inquiry.product}")
        log("リビジョン: ${inquiry.revision}")
        if (!inquiry.isOpticalDrive) {
            log("⚠ 光学ドライブではありません (デバイス種別 0x%02X)".format(inquiry.peripheralType))
            return
        }

        section("ディスク状態 (TEST UNIT READY)")
        val state = drive.waitUntilReady { log("  … $it") }
        when (state) {
            OpticalDrive.ReadyState.READY -> log("準備完了")
            OpticalDrive.ReadyState.NO_MEDIUM -> {
                log("ディスクが入っていません。挿入して再実行してください")
                return
            }
            OpticalDrive.ReadyState.TIMEOUT -> {
                log("⚠ 準備完了になりませんでした。電源不足の可能性があります")
                return
            }
        }

        section("ディスク種別 (GET CONFIGURATION)")
        val profile = step { drive.currentProfile() }
        profile?.let { log("プロファイル: ${Profiles.name(it)}") }

        section("容量 (READ CAPACITY)")
        step { drive.readCapacity() }?.let {
            log("セクタ数: ${it.sectors} × ${it.blockLength}バイト = ${"%.1f".format(it.bytes / 1_048_576.0)} MiB")
        }

        section("トラック一覧 (READ TOC)")
        val toc = step { drive.readToc() }
        toc?.let { logToc(it) }

        val firstData = toc?.tracks?.firstOrNull { it.isData }
        val dataStart = firstData?.lba ?: 0

        section("ファイルシステム (READ(10) LBA ${dataStart + 16})")
        step { drive.read2048(dataStart + 16) }?.let { sector ->
            val pvd = IsoVolumeDescriptor.parsePrimary(sector)
            if (pvd != null) {
                log("ISO9660 を検出: ボリューム名=\"${pvd.volumeId}\" システム=\"${pvd.systemId}\"")
            } else {
                log("ISO9660 の記述子が見つかりません（先頭: ${sector.hex(0, 16)}）")
            }
        }

        // プロファイルが取れないドライブ向けに、リードアウト位置（CDは最大でも約40万セクタ）でも判定する
        val isCd = profile?.let { Profiles.isCd(it) }
            ?: ((toc?.leadOut?.lba ?: Int.MAX_VALUE) < 400_000)
        if (isCd) {
            rawReadChecks(dataStart, toc)
        } else {
            log("")
            log("DVD系のため Raw sector read の確認は省略します")
        }

        section("読み取り速度")
        step { measureSpeed(dataStart + 16, isCd) }
    }

    private fun rawReadChecks(dataStart: Int, toc: Toc?) {
        section("Raw sector read (READ CD 2352バイト)")
        step { drive.readRaw(dataStart + 16) }?.let { sector ->
            log("Sync: ${if (RawSector.hasSync(sector)) "あり" else "なし"} / モード: ${RawSector.mode(sector) ?: "-"}")
            val headerLba = RawSector.headerLba(sector)
            log("Header address: ${headerLba ?: "-"} (要求 ${dataStart + 16})" +
                if (headerLba == dataStart + 16) " ✓" else " ⚠ 不一致")
            RawSector.userDataOffset(sector)
                ?.let { IsoVolumeDescriptor.parsePrimary(sector, it) }
                ?.let { log("ユーザーデータ内に ISO9660 記述子を確認 ✓") }
        }

        toc?.tracks?.firstOrNull { !it.isData }?.let { audio ->
            section("音声トラック読み取り (トラック ${audio.track})")
            step { drive.readRaw(audio.lba + 75) }?.let {
                val silent = it.all { b -> b.toInt() == 0 }
                log("2352バイト取得 ✓${if (silent) "（無音）" else ""}")
            }
        }

        section("Batch read")
        batchReadChecks(dataStart)

        section("Offset detection (reading data sectors as audio)")
        when (val result = OffsetDetector.detect(transport, dataStart + 16)) {
            is OffsetDetector.Result.Detected ->
                log("Combined offset: %+dサンプル（%+dバイト）✓".format(result.samples, result.shiftBytes))
            is OffsetDetector.Result.Failed -> log("✗ ${result.reason}")
        }

        section("Subchannel read")
        // 0x02 = Q（16バイト整形済み）、0x01 = 生P-W（96バイト）。LibCrypt対策やRedump品質の吸い出しに必要
        listOf(0x02 to "Q (2352+16)", 0x01 to "Raw P-W (2352+96)").forEach { (sub, label) ->
            val length = RawSector.SIZE + if (sub == 0x02) 16 else 96
            try {
                val data = transport.execute(Cdb.readCd(dataStart + 16, 1, subChannel = sub), length, 30_000)
                log("$label: ${if (data.size == length) "対応 ✓" else "応答 ${data.size}バイト ⚠"}")
            } catch (e: Exception) {
                log("$label: 非対応 (${e.message})")
            }
        }
    }

    /** CDは生読み（ゲームCDには2048バイトでは読めないセクタが混ざるため）、DVDは READ(10) で測る。 */
    /**
     * 1コマンドで何セクタまで生読みできるかを調べる。失敗するとしばらく通信が戻らないことがあるので、
     * 少ない数から増やしていき、最初に失敗したところで止める。
     */
    private fun batchReadChecks(dataStart: Int) {
        val bot = transport as? BulkOnlyTransport
        listOf(0x00 to "Raw", 0x02 to "Raw+Q").forEach { (sub, label) ->
            val sectorSize = RawSector.SIZE + if (sub == 0x02) 16 else 0
            var lastGood = 0
            for (count in listOf(1, 4, 8, 10, 12, 13, 14, 16, 20, 24, 27)) {
                val overrunsBefore = bot?.overrunCount ?: 0
                val t0 = System.nanoTime()
                try {
                    val data = transport.execute(
                        Cdb.readCd(dataStart + 100, count, subChannel = sub), count * sectorSize, 30_000,
                    )
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    val overrun = if ((bot?.overrunCount ?: 0) > overrunsBefore) {
                        " ⚠ overrun ${bot?.lastOverrunBytes}バイト"
                    } else {
                        ""
                    }
                    log("$label×$count (${count * sectorSize}B): ${if (data.size == count * sectorSize) "✓" else "応答 ${data.size}B ⚠"} ${ms}ms$overrun")
                    lastGood = count
                } catch (e: Exception) {
                    log("$label×$count (${count * sectorSize}B): ✗ ${(System.nanoTime() - t0) / 1_000_000}ms ${e.message}")
                    recoveryProbe()
                    break
                }
            }
            log("→ $label は ${lastGood}セクタまで成功")
        }
    }

    /** 失敗後に通信が戻るまでの様子を見る。 */
    private fun recoveryProbe() {
        repeat(3) { attempt ->
            val t0 = System.nanoTime()
            try {
                drive.readRaw(16)
                log("  recovery probe ${attempt + 1}: ✓ ${(System.nanoTime() - t0) / 1_000_000}ms")
                return
            } catch (e: Exception) {
                log("  recovery probe ${attempt + 1}: ✗ ${(System.nanoTime() - t0) / 1_000_000}ms ${e.message}")
            }
        }
    }

    private fun measureSpeed(start: Int, isCd: Boolean) {
        val blocksPerRead = 24
        val reads = 40
        val sectorSize = if (isCd) RawSector.SIZE else 2048
        val read: (Int) -> Unit =
            if (isCd) { lba -> drive.readRaw(lba, blocksPerRead) } else { lba -> drive.read2048(lba, blocksPerRead) }
        read(start) // スピンアップ分を除外
        val begin = System.nanoTime()
        repeat(reads) { read(start + blocksPerRead * (it + 1)) }
        val seconds = (System.nanoTime() - begin) / 1e9
        val mib = blocksPerRead * reads * sectorSize / 1_048_576.0
        log("%.1f MiB を %.2f 秒 → %.2f MiB/s".format(mib, seconds, mib / seconds))
    }

    private fun logToc(toc: Toc) {
        log("トラック ${toc.firstTrack}〜${toc.lastTrack}")
        toc.tracks.forEach { track ->
            val length = toc.lengthOf(track)
            log("  #%02d %s 開始 %s (LBA %d) 長さ %s".format(
                track.track,
                if (track.isData) "データ" else "音声 ",
                lbaToMsf(track.lba),
                track.lba,
                length?.let { "${it}セクタ" } ?: "?",
            ))
        }
        toc.leadOut?.let { log("  Lead-out ${lbaToMsf(it.lba)} (LBA ${it.lba})") }
    }

    private fun section(title: String) {
        log("")
        log("■ $title")
    }

    private inline fun <T> step(block: () -> T): T? = try {
        block()
    } catch (e: Exception) {
        log("✗ ${e.message ?: e.javaClass.simpleName}")
        null
    }

    private fun ByteArray.hex(from: Int, length: Int) =
        (from until minOf(size, from + length)).joinToString(" ") { "%02X".format(this[it]) }
}
