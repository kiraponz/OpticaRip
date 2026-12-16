package com.kira3.imageripping.drive

import com.kira3.imageripping.rip.GameId
import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.IsoVolumeDescriptor
import com.kira3.imageripping.scsi.Profiles
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiTransport
import com.kira3.imageripping.scsi.Toc
import com.kira3.imageripping.scsi.lbaToMsf
import com.kira3.imageripping.usb.BulkOnlyTransport
import com.kira3.imageripping.R
import com.kira3.imageripping.t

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
        section(t(R.string.diag_sec_inquiry))
        val inquiry = step { drive.inquiry() } ?: return
        log(t(R.string.diag_vendor, inquiry.vendor))
        log(t(R.string.diag_product, inquiry.product))
        log(t(R.string.diag_revision, inquiry.revision))
        if (!inquiry.isOpticalDrive) {
            log(t(R.string.diag_not_optical, inquiry.peripheralType))
            return
        }

        val gdDriver = GdRomDrivers.match(inquiry, drive)
        if (gdDriver != null) {
            section(t(R.string.diag_sec_gdrom))
            gdDriver.probeSupport(log)
        }

        section(t(R.string.diag_sec_tur))
        val state = drive.waitUntilReady { log("  … $it") }
        when (state) {
            OpticalDrive.ReadyState.READY -> log(t(R.string.diag_ready))
            OpticalDrive.ReadyState.NO_MEDIUM -> {
                log(t(R.string.diag_no_disc))
                return
            }
            OpticalDrive.ReadyState.TIMEOUT -> {
                log(t(R.string.diag_not_ready))
                return
            }
        }

        section(t(R.string.diag_sec_config))
        val profile = step { drive.currentProfile() }
        profile?.let { log(t(R.string.diag_profile, Profiles.name(it))) }

        section(t(R.string.diag_sec_capacity))
        step { drive.readCapacity() }?.let {
            log(t(R.string.diag_sectors, it.sectors, it.blockLength, "%.1f".format(it.bytes / 1_048_576.0)))
        }

        section(t(R.string.diag_sec_toc))
        val toc = step { drive.readToc() }
        toc?.let { logToc(it) }

        val firstData = toc?.tracks?.firstOrNull { it.isData }
        val dataStart = firstData?.lba ?: 0

        section(t(R.string.diag_sec_fs, dataStart + 16))
        step { drive.read2048(dataStart + 16) }?.let { sector ->
            val pvd = IsoVolumeDescriptor.parsePrimary(sector)
            if (pvd != null) {
                log(t(R.string.diag_iso_found, pvd.volumeId, pvd.systemId))
            } else {
                log(t(R.string.diag_iso_missing, sector.hex(0, 16)))
            }
        }

        // プロファイルが取れないドライブ向けに、リードアウト位置（CDは最大でも約40万セクタ）でも判定する
        val isCd = profile?.let { Profiles.isCd(it) }
            ?: ((toc?.leadOut?.lba ?: Int.MAX_VALUE) < 400_000)
        if (isCd) {
            if (firstData != null && gdDriver == null) {
                val boot = runCatching { drive.readUserData(firstData.lba) }.getOrNull()
                if (boot != null && GameId.isDreamcast(boot)) {
                    section(t(R.string.diag_sec_gdrom))
                    log(t(R.string.diag_gdrom_unsupported_drive))
                }
            }
            rawReadChecks(dataStart, toc)
        } else {
            log("")
            log(t(R.string.diag_skip_raw))
        }

        section(t(R.string.diag_sec_speed))
        step { measureSpeed(dataStart + 16, isCd) }
    }

    private fun rawReadChecks(dataStart: Int, toc: Toc?) {
        section(t(R.string.diag_sec_raw))
        step { drive.readRaw(dataStart + 16) }?.let { sector ->
            log(t(R.string.diag_sync_mode, if (RawSector.hasSync(sector)) t(R.string.yes_present) else t(R.string.no_absent), RawSector.mode(sector) ?: "-"))
            val headerLba = RawSector.headerLba(sector)
            log(t(R.string.diag_header_addr, headerLba ?: "-", dataStart + 16) +
                if (headerLba == dataStart + 16) " ✓" else t(R.string.diag_mismatch))
            RawSector.userDataOffset(sector)
                ?.let { IsoVolumeDescriptor.parsePrimary(sector, it) }
                ?.let { log(t(R.string.diag_iso_in_user)) }
        }

        toc?.tracks?.firstOrNull { !it.isData }?.let { audio ->
            section(t(R.string.diag_sec_audio, audio.track))
            step { drive.readRaw(audio.lba + 75) }?.let {
                val silent = it.all { b -> b.toInt() == 0 }
                log(t(R.string.diag_got_2352, if (silent) t(R.string.diag_silent) else ""))
            }
        }

        section("Batch read")
        batchReadChecks(dataStart)

        section("Offset detection (reading data sectors as audio)")
        when (val result = OffsetDetector.detect(transport, dataStart + 16)) {
            is OffsetDetector.Result.Detected ->
                log(t(R.string.diag_offset, result.samples, result.shiftBytes))
            is OffsetDetector.Result.Failed -> log("✗ ${result.reason}")
        }

        section("Subchannel read")
        // 0x02 = Q（16バイト整形済み）、0x01 = 生P-W（96バイト）。LibCrypt対策やRedump品質の吸い出しに必要
        listOf(0x02 to "Q (2352+16)", 0x01 to "Raw P-W (2352+96)").forEach { (sub, label) ->
            val length = RawSector.SIZE + if (sub == 0x02) 16 else 96
            try {
                val data = transport.execute(Cdb.readCd(dataStart + 16, 1, subChannel = sub), length, 30_000)
                log(if (data.size == length) t(R.string.diag_supported, label) else t(R.string.diag_response_bytes, label, data.size))
            } catch (e: Exception) {
                log(t(R.string.diag_unsupported, label, e.message))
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
                        t(R.string.diag_overrun, bot?.lastOverrunBytes)
                    } else {
                        ""
                    }
                    log(t(R.string.diag_batch, label, count, count * sectorSize, if (data.size == count * sectorSize) "✓" else t(R.string.diag_response_b, data.size), ms, overrun))
                    lastGood = count
                } catch (e: Exception) {
                    log("$label×$count (${count * sectorSize}B): ✗ ${(System.nanoTime() - t0) / 1_000_000}ms ${e.message}")
                    recoveryProbe()
                    break
                }
            }
            log(t(R.string.diag_upto, label, lastGood))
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
        log(t(R.string.diag_speed, mib, seconds, mib / seconds))
    }

    private fun logToc(toc: Toc) {
        log(t(R.string.diag_tracks, toc.firstTrack, toc.lastTrack))
        toc.tracks.forEach { track ->
            val length = toc.lengthOf(track)
            log(t(R.string.diag_track_row, 
                track.track,
                if (track.isData) t(R.string.track_data) else t(R.string.track_audio),
                lbaToMsf(track.lba),
                track.lba,
                length?.let { t(R.string.track_sectors, it) } ?: "?",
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
