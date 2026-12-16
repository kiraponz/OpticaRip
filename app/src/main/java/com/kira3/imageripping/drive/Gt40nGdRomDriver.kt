package com.kira3.imageripping.drive

import com.kira3.imageripping.R
import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.InquiryData
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import com.kira3.imageripping.scsi.ScsiException
import com.kira3.imageripping.t
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * HL-DT-ST DVDRAM GT40N (Panasonic MN103S, FW 1.00) 向け Dreamcast GD-ROM ドライバ。
 *
 * - Flash ROM / EEPROM への書き込みは一切行わない（WRITE BUFFER は揮発性 SDRAM 専用の mode=0x02 のみ）。
 * - 揮発性 SDRAM / CPU A SRAM / CPU B SRAM へのパッチは、終了・エラー・キャンセル時を含めて
 *   `finally`（NonCancellable）で無条件に復元し、リードバック検証を行う。
 */
class Gt40nGdRomDriver(
    private val drive: OpticalDrive,
    private val innerSpeedKbps: Int = SPEED_4X_KBPS,
    private val outerSpeedKbps: Int = SPEED_8X_KBPS,
    private val outerRetries: Int = 3,
    private val pollDelayMs: Long = 20L,
) : GdRomDriver {

    private val transport get() = drive.transport

    override val displayName: String = "HL-DT-ST DVDRAM GT40N (FW 1.00)"

    override fun probeSupport(log: (String) -> Unit): Boolean {
        return try {
            val sdram = readSdram(0x000000, 16)
            val sram = f1Read(CPUA_5C_PTR, 4)
            if (sdram.size == 16 && sram.size == 4) {
                log(t(R.string.diag_gdrom_gt40n_ok, displayName))
                true
            } else {
                log(t(R.string.diag_gdrom_gt40n_ng, "unexpected length"))
                false
            }
        } catch (e: Exception) {
            log(t(R.string.diag_gdrom_gt40n_ng, e.message ?: e.javaClass.simpleName))
            false
        }
    }

    override suspend fun ripFullDisc(
        outDir: File,
        log: (String) -> Unit,
        onProgress: (label: String, doneSectors: Long, totalSectors: Long) -> Unit,
    ): GdRipOutcome {
        outDir.mkdirs()
        ensureLdReady()

        // 全体の推定セクタ数（LD + HD 504,150 セクタ）。HD 検出後に正確な値で更新する
        val toc = drive.readToc()
        val t1 = toc.tracks.firstOrNull { it.track == 1 }
            ?: throw ScsiException("LD Track 1 not found in TOC")
        val t2 = toc.tracks.firstOrNull { it.track == 2 }
            ?: throw ScsiException("LD Track 2 not found in TOC")
        val leadOut = toc.leadOut?.lba
            ?: throw ScsiException("LD Lead-out not found in TOC")

        val ldTracks = listOf(
            GdTrackInfo(1, 0x04, t1.lba, t2.lba - 150 - 1),
            GdTrackInfo(2, 0x00, t2.lba, leadOut - 1),
        )
        val ldTotal = ldTracks.sumOf { it.sectors.toLong() }
        val estimatedTotal = ldTotal + (HD_END_LBA - HD_START_LBA + 1L)
        var doneSectors = 0L

        // PHASE 1: LD Area
        log(t(R.string.log_gdrom_phase_ld))
        for (trk in ldTracks) {
            val kind = if (trk.isData) "DATA" else "AUDIO"
            log("  Track %02d (%s): LBA %d..%d (%d sectors)".format(trk.number, kind, trk.startLba, trk.endLba, trk.sectors))
        }
        ripLdTracks(ldTracks, outDir, log) { count, trkNum ->
            doneSectors += count
            onProgress(t(R.string.progress_gdrom_track, trkNum), doneSectors, estimatedTotal)
        }

        // Backup all volatile SDRAM/SRAM regions before Phase 2/3
        val origToc = TOC_SPECS.associate { (off, len) -> off to readSdram(off, len) }
        val blkAa8 = HOOK_AA8 and 0xF.inv()
        val inAa8 = HOOK_AA8 and 0xF
        val origBlkAa8 = readSdram(blkAa8, 16)
        val origPtrAa8 = readU32Le(origBlkAa8, inAa8)

        val blkBcc = HOOK_BCC and 0xF.inv()
        val inBcc = HOOK_BCC and 0xF
        val origBlkBcc = readSdram(blkBcc, 16)
        val origPtrBcc = readU32Le(origBlkBcc, inBcc)
        if (origPtrBcc != ORIG_BCC_FN) {
            throw ScsiException(
                "Unexpected GT40N Vec 0x0FEBCC: 0x%08X (expected 0x%08X)".format(origPtrBcc, ORIG_BCC_FN),
            )
        }

        val stubArm = buildArmViaAa8Stub(origPtrAa8)
        val cbCode = buildPerSectorCb()
        val restCode = buildRestoreC0cStub(origPtrAa8)
        val d1Stub = buildCpuaD1Stub()
        val bccStub = buildNo495kWrapBcc()
        val msfStub = buildIncMsfC9()
        val copyStub = buildCpubRomCopyStub(origPtrAa8, ORIG_BD8_FN, 0x88800000.toInt() + MSFBLK_OFF, MSFBLK_LEN)

        val origStub = readSdram(STUB_OFF, stubArm.size)
        val origMark = readSdram(MARK_OFF, 96)
        val origCb = readSdram(CB_OFF, cbCode.size)
        val origRest = readSdram(REST_OFF, restCode.size)
        val origD1 = readSdram(D1_STUB_OFF, d1Stub.size)
        val origBcc = readSdram(BCC_OFF, bccStub.size)
        val origMsf = readSdram(MSF_OFF, msfStub.size)
        val origCopy = readSdram(COPY_OFF, copyStub.size)
        val origMsfb = readSdram(MSFBLK_OFF, MSFBLK_LEN)
        val orig5c = f1Read(CPUA_5C_PTR, 4)

        val patchedAa8Copy = origBlkAa8.copyOf().also { writeU32Le(it, inAa8, COPY_CPU) }
        val patchedAa8Arm = origBlkAa8.copyOf().also { writeU32Le(it, inAa8, STUB_CPU) }
        val patchedAa8Rest = origBlkAa8.copyOf().also { writeU32Le(it, inAa8, REST_CPU) }
        val patchedBcc = origBlkBcc.copyOf().also { writeU32Le(it, inBcc, BCC_CPU) }

        var armedC0c = false
        try {
            // CPU B マスク ROM から 704B の MSF ヘルパを動的コピーし署名検証
            writeSdram(MARK_OFF, ByteArray(96))
            writeSdram(COPY_OFF, copyStub)
            try {
                writeSdram(blkAa8, patchedAa8Copy)
                transport.execute(Cdb.testUnitReady())
            } finally {
                withContext(NonCancellable) { writeSdram(blkAa8, origBlkAa8) }
            }
            val msfBlk = readSdram(MSFBLK_OFF, MSFBLK_LEN).copyOf()
            val sigOff = 0xB902 - 0xB82A
            if (msfBlk[sigOff] != 0xA5.toByte() ||
                msfBlk[sigOff + 1] != 0x0A.toByte() ||
                msfBlk[sigOff + 2] != 0xC5.toByte() ||
                msfBlk[sigOff + 3] != 0x51.toByte()
            ) {
                throw ScsiException("GT40N CPU B ROM signature mismatch at 0x4000B902; aborting safely.")
            }
            msfBlk[0xB903 - 0xB82A] = 0x0C
            writeSdram(MSFBLK_OFF, msfBlk)

            // PHASE 2: Subcode-Q 二分探索で HD トラック構成を自動検出し、HD Audio を吸い出す
            log(t(R.string.log_gdrom_phase_hd_discover))
            applyTocMode(origToc, dataMode = false)
            drive.setSpeed(innerSpeedKbps)
            val hdTracks = discoverHdTracks()
            for (trk in hdTracks) {
                val kind = if (trk.isData) "DATA" else "AUDIO"
                log("  Track %02d (%s): LBA %d..%d (%d sectors)".format(trk.number, kind, trk.startLba, trk.endLba, trk.sectors))
            }

            val totalSectors = ldTotal + hdTracks.sumOf { it.sectors.toLong() }

            for (trk in hdTracks.filter { !it.isData }) {
                currentCoroutineContext().ensureActive()
                val outFile = File(outDir, trk.gdiFileName)
                log(t(R.string.log_ripping_track, trk.number, trk.gdiFileName))
                drive.setSpeed(if (trk.startLba < 60_000) innerSpeedKbps else outerSpeedKbps)
                FileOutputStream(outFile).buffered().use { out ->
                    var cur = trk.startLba
                    while (cur <= trk.endLba) {
                        currentCoroutineContext().ensureActive()
                        val n = minOf(16, trk.endLba - cur + 1)
                        val raw = readCdRetry(cur, n)
                        out.write(raw)
                        cur += n
                        doneSectors += n
                        onProgress(t(R.string.progress_gdrom_track, trk.number), doneSectors, totalSectors)
                    }
                }
            }

            // PHASE 3: DATA-TOC へ切替、全 HD Data トラックを吸い出す（外周ストリーマー含む）
            log(t(R.string.log_gdrom_phase_hd_data))
            applyTocMode(origToc, dataMode = true)
            drive.setSpeed(innerSpeedKbps)

            writeSdram(STUB_OFF, stubArm)
            writeSdram(CB_OFF, cbCode)
            writeSdram(REST_OFF, restCode)
            writeSdram(D1_STUB_OFF, d1Stub)
            writeSdram(BCC_OFF, bccStub)
            writeSdram(MSF_OFF, msfStub)
            writeSdram(MARK_OFF, ByteArray(96))
            f1Write(CPUA_5C_PTR, packU32Le(D1_STUB_CPU))
            writeSdram(blkBcc, patchedBcc)

            var streamMissing = emptyList<Int>()
            var maxDelta = 0

            for (trk in hdTracks.filter { it.isData }) {
                currentCoroutineContext().ensureActive()
                val outFile = File(outDir, trk.gdiFileName)
                val needsStream = trk.endLba >= SWITCH_LBA
                val readCdEnd = if (needsStream) SWITCH_LBA - 1 else trk.endLba

                log(t(R.string.log_ripping_track, trk.number, trk.gdiFileName))
                drive.setSpeed(if (trk.startLba < 60_000) innerSpeedKbps else outerSpeedKbps)
                var gearedUp = trk.startLba >= 60_000

                RandomAccessFile(outFile, "rw").use { raf ->
                    var lba = trk.startLba
                    while (lba <= readCdEnd) {
                        currentCoroutineContext().ensureActive()
                        if (!gearedUp && lba >= 60_000) {
                            drive.setSpeed(outerSpeedKbps)
                            gearedUp = true
                            log(t(R.string.log_gdrom_gear_up, outerSpeedKbps, lba))
                        }

                        if (needsStream && !armedC0c && lba >= ARM_AT_LBA) {
                            try {
                                writeSdram(blkAa8, patchedAa8Arm)
                                transport.execute(Cdb.testUnitReady())
                                armedC0c = true
                            } finally {
                                withContext(NonCancellable) { writeSdram(blkAa8, origBlkAa8) }
                            }
                            log(t(R.string.log_gdrom_armed_outer, lba))
                        }

                        var cnt = minOf(16, readCdEnd - lba + 1)
                        if (needsStream && !armedC0c && lba < ARM_AT_LBA && ARM_AT_LBA < lba + cnt) {
                            cnt = ARM_AT_LBA - lba
                        }

                        val raw = readCdRetry(lba, cnt)
                        raf.write(raw)
                        lba += cnt
                        doneSectors += cnt
                        onProgress(t(R.string.progress_gdrom_track, trk.number), doneSectors, totalSectors)
                    }

                    if (needsStream) {
                        log(t(R.string.log_gdrom_outer_start))
                        val streamStartF = SWITCH_LBA + 150
                        val streamEndF = trk.endLba + 150
                        val streamTotal = streamEndF - streamStartF + 1
                        val seen = BooleanArray(streamTotal)
                        val baseDone = doneSectors

                        raf.setLength(trk.sectors.toLong() * RawSector.SIZE)

                        var (uniqueCount, passMaxDelta) = runOuterStreamPass(
                            raf, trk.startLba, trk.endLba, seen,
                        ) { captured ->
                            onProgress(t(R.string.progress_gdrom_outer), baseDone + captured, totalSectors)
                        }
                        maxDelta = maxOf(maxDelta, passMaxDelta)

                        for (retry in 1..outerRetries) {
                            if (uniqueCount >= streamTotal) break
                            currentCoroutineContext().ensureActive()
                            val missingNow = streamTotal - uniqueCount
                            log(t(R.string.log_gdrom_outer_retry, retry, outerRetries, missingNow))
                            disarmCpubHooks(blkAa8, origBlkAa8, patchedAa8Rest)
                            armedC0c = false
                            prestreamAndArmOuter(blkAa8, origBlkAa8, patchedAa8Arm, innerSpeedKbps)
                            armedC0c = true
                            val (u, md) = runOuterStreamPass(
                                raf, trk.startLba, trk.endLba, seen,
                            ) { captured ->
                                onProgress(t(R.string.progress_gdrom_outer), baseDone + captured, totalSectors)
                            }
                            uniqueCount = u
                            maxDelta = maxOf(maxDelta, md)
                        }
                        doneSectors = baseDone + uniqueCount
                        streamMissing = seen.indices.filter { !seen[it] }.map { streamStartF + it - 150 }
                        log(t(R.string.log_gdrom_outer_done, uniqueCount, streamTotal, streamMissing.size, maxDelta))
                    }
                }
            }

            val allTracks = (ldTracks + hdTracks).sortedBy { it.number }
            writeGdiFile(File(outDir, "disc.gdi"), allTracks)
            return GdRipOutcome(allTracks, streamMissing, maxDelta)
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    if (armedC0c) {
                        disarmCpubHooks(blkAa8, origBlkAa8, patchedAa8Rest)
                    }
                    writeSdram(blkBcc, origBlkBcc)
                    writeSdram(BCC_OFF, origBcc)
                    writeSdram(MSF_OFF, origMsf)
                    writeSdram(COPY_OFF, origCopy)
                    writeSdram(MSFBLK_OFF, origMsfb)
                    f1Write(CPUA_5C_PTR, orig5c)
                    writeSdram(D1_STUB_OFF, origD1)
                    writeSdram(STUB_OFF, origStub)
                    writeSdram(MARK_OFF, origMark)
                    writeSdram(CB_OFF, origCb)
                    writeSdram(REST_OFF, origRest)
                    drive.setSpeed(Cdb.SPEED_MAX)
                    var allTocOk = true
                    for ((off, data) in origToc) {
                        writeSdram(off, data)
                        if (!readSdram(off, data.size).contentEquals(data)) allTocOk = false
                    }
                    var ldOk = false
                    repeat(4) {
                        if (!ldOk) {
                            ldOk = runCatching { drive.readRaw(0, 1).size == RawSector.SIZE }.getOrDefault(false)
                            if (!ldOk) delay(500)
                        }
                    }
                    log(t(R.string.log_gdrom_restored, allTocOk.toString(), ldOk.toString()))
                }.onFailure { e ->
                    log(t(R.string.log_gdrom_restore_warn, e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    override suspend fun readLdTrack2WithPregap(startLba: Int, endLba: Int, log: (String) -> Unit): ByteArray {
        ensureLdReady()
        val readEnd = endLba - LD_TAIL_PAD_SECTORS
        drive.setSpeed(outerSpeedKbps)
        try {
            val seen = mutableSetOf<String>()
            repeat(3) { pass ->
                currentCoroutineContext().ensureActive()
                val buf = ByteArrayOutputStream((endLba - startLba + 1) * RawSector.SIZE)
                var cur = startLba
                while (cur <= readEnd) {
                    currentCoroutineContext().ensureActive()
                    val n = minOf(16, readEnd - cur + 1)
                    buf.write(readCdRetry(cur, n))
                    cur += n
                }
                buf.write(ByteArray(LD_TAIL_PAD_SECTORS * RawSector.SIZE))
                val data = buf.toByteArray()
                val sha1 = sha1Hex(data)
                log(t(R.string.log_gdrom_ld_reread_pass, pass + 1, sha1))
                if (!seen.add(sha1)) return data
            }
            throw ScsiException("No two matching LD Track 2 reads")
        } finally {
            withContext(NonCancellable) { drive.setSpeed(Cdb.SPEED_MAX) }
        }
    }

    override suspend fun readHdRange(startLba: Int, endExcl: Int, dataMode: Boolean, log: (String) -> Unit): ByteArray {
        ensureLdReady()
        val origToc = TOC_SPECS.associate { (off, len) -> off to readSdram(off, len) }
        try {
            var currentDataMode = dataMode
            val cap = applyTocModeVerified(origToc, dataMode = currentDataMode, requiredLba = endExcl)
            log("  HD re-read LBA %d..%d (dataMode=%s, cap=%d)".format(startLba, endExcl - 1, currentDataMode, cap))
            drive.setSpeed(innerSpeedKbps)
            val buf = ByteArrayOutputStream((endExcl - startLba) * RawSector.SIZE)
            var cur = startLba
            while (cur < endExcl) {
                currentCoroutineContext().ensureActive()
                val n = minOf(16, endExcl - cur)
                val raw = try {
                    readCdRetry(cur, n)
                } catch (e: ScsiException) {
                    val isIllegal = e.message?.contains("SK=5 ASC=21") == true || e.message?.contains("SK=5 ASC=64") == true
                    if (isIllegal && currentDataMode) {
                        // Audio→Data 境界プリギャップ等で DATA-TOC が拒否された場合は AUDIO-TOC で生2352Bを読む
                        log("  Switching HD re-read to AUDIO-TOC mode at LBA $cur (${e.message})")
                        currentDataMode = false
                        applyTocModeVerified(origToc, dataMode = false, requiredLba = endExcl)
                        drive.setSpeed(innerSpeedKbps)
                        readCdRetry(cur, n)
                    } else if (e.message?.contains("SK=5 ASC=21") == true) {
                        ensureLdReady()
                        applyTocModeVerified(origToc, dataMode = currentDataMode, requiredLba = endExcl)
                        drive.setSpeed(innerSpeedKbps)
                        readCdRetry(cur, n)
                    } else {
                        throw e
                    }
                }
                buf.write(raw)
                cur += n
            }
            return buf.toByteArray()
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    drive.setSpeed(Cdb.SPEED_MAX)
                    for ((off, data) in origToc) writeSdram(off, data)
                    runCatching { drive.readRaw(0, 1) }
                }
            }
        }
    }

    private suspend fun applyTocModeVerified(origToc: Map<Int, ByteArray>, dataMode: Boolean, requiredLba: Int): Long {
        var cap = 0L
        repeat(3) {
            applyTocMode(origToc, dataMode = dataMode)
            cap = runCatching { drive.readCapacity().sectors }.getOrDefault(0L)
            if (cap >= requiredLba) return cap
            delay(300)
        }
        applyTocMode(origToc, dataMode = dataMode)
        return runCatching { drive.readCapacity().sectors }.getOrDefault(cap)
    }

    // ---- Low-level GT40N SDRAM / 0xF1 / SubQ / TOC helpers ----

    internal fun readSdram(offset: Int, length: Int): ByteArray {
        val out = ByteArray(length)
        var pos = 0
        while (pos < length) {
            val n = minOf(0x8000, length - pos)
            val chunk = transport.execute(Cdb.readBuffer(0x01, 0x00, offset + pos, n), n)
            if (chunk.size != n) {
                throw ScsiException("READ BUFFER short read at 0x%06X: got %d/%d".format(offset + pos, chunk.size, n))
            }
            chunk.copyInto(out, pos)
            pos += n
        }
        return out
    }

    internal fun writeSdram(offset: Int, data: ByteArray) {
        val cdb = Cdb.writeBufferSdram(offset, data.size)
        transport.executeOut(cdb, data)
    }

    internal fun f1Read(addr: Int, length: Int): ByteArray {
        val data = transport.execute(Cdb.vendorF1(write = false, address = addr, length = length), length, timeoutMs = 5_000)
        if (data.size != length) {
            throw ScsiException("0xF1 read 0x%08X short: %d/%d".format(addr, data.size, length))
        }
        return data
    }

    internal fun f1Write(addr: Int, payload: ByteArray) {
        transport.executeOut(Cdb.vendorF1(write = true, address = addr, length = payload.size), payload, timeoutMs = 5_000)
    }

    private suspend fun ensureLdReady() {
        var lastError: Exception? = null
        repeat(4) {
            try {
                if (drive.readRaw(0, 1).size == RawSector.SIZE) return
            } catch (e: ScsiCheckConditionException) {
                lastError = e
            }
            delay(500)
        }
        throw ScsiException("LD LBA 0 not ready: ${lastError?.message ?: "unknown"}")
    }

    private suspend fun applyTocMode(origToc: Map<Int, ByteArray>, dataMode: Boolean) {
        val b0 = origToc.getValue(0x0A46C0).copyOf()
        writeU32Le(b0, 0x2C, 547070)
        b0[0x30] = 0x7A
        b0[0x31] = 0x08
        b0[0x32] = 0x00

        val b1 = origToc.getValue(0x0AFE00).copyOf()
        b1[0x06] = 0x7A
        b1[0x07] = 0x08
        b1[0x08] = 0x00

        val b2 = origToc.getValue(0x0B1380).copyOf()
        writeU32Le(b2, 0x10, 549599)

        val b3 = origToc.getValue(0x0B1780).copyOf()
        writeU32Le(b3, 0x00, 549600)

        if (dataMode) {
            b0[0x0A] = 0x14
            b0[0x28] = 0x14
            b1[0x15] = 0x14
            b2[0x14] = 0x01
        }
        writeSdram(0x0A46C0, b0)
        writeSdram(0x0AFE00, b1)
        writeSdram(0x0B1380, b2)
        writeSdram(0x0B1780, b3)
        runCatching { transport.execute(Cdb.readCapacity(), 8) }
        if (drive.waitUntilReady() != OpticalDrive.ReadyState.READY) {
            throw ScsiException("Drive not ready after volatile TOC patch")
        }
    }

    private suspend fun ripLdTracks(
        ldTracks: List<GdTrackInfo>,
        outDir: File,
        log: (String) -> Unit,
        onSectors: (Int, Int) -> Unit,
    ) {
        for (trk in ldTracks) {
            currentCoroutineContext().ensureActive()
            val outFile = File(outDir, trk.gdiFileName)
            log(t(R.string.log_ripping_track, trk.number, trk.gdiFileName))
            val isTrack2 = trk.number == 2
            val readEnd = if (isTrack2) maxOf(trk.startLba - 1, trk.endLba - LD_TAIL_PAD_SECTORS) else trk.endLba
            FileOutputStream(outFile).buffered().use { out ->
                var cur = trk.startLba
                while (cur <= readEnd) {
                    currentCoroutineContext().ensureActive()
                    val n = minOf(16, readEnd - cur + 1)
                    out.write(readCdRetry(cur, n))
                    cur += n
                    onSectors(n, trk.number)
                }
                if (isTrack2) {
                    val pad = trk.endLba - readEnd
                    if (pad > 0) {
                        out.write(ByteArray(pad * RawSector.SIZE))
                        onSectors(pad, trk.number)
                    }
                }
            }
        }
    }

    private suspend fun readCdRetry(lba: Int, count: Int, retries: Int = 4): ByteArray {
        var lastErr: Exception? = null
        repeat(retries) {
            currentCoroutineContext().ensureActive()
            try {
                val data = drive.readRaw(lba, count)
                if (data.size == count * RawSector.SIZE) return data
            } catch (e: ScsiCheckConditionException) {
                lastErr = e
                if (e.sense?.isBecomingReady == true || e.sense?.isUnitAttention == true) {
                    drive.waitUntilReady(timeoutMs = 15_000)
                }
            }
            delay(250)
        }
        if (count > 1) {
            val out = ByteArray(count * RawSector.SIZE)
            for (i in 0 until count) {
                var got: ByteArray? = null
                repeat(retries) {
                    if (got == null) {
                        currentCoroutineContext().ensureActive()
                        try {
                            val d1 = drive.readRaw(lba + i, 1)
                            if (d1.size == RawSector.SIZE) got = d1
                        } catch (e: ScsiCheckConditionException) {
                            lastErr = e
                            if (e.sense?.isBecomingReady == true || e.sense?.isUnitAttention == true) {
                                drive.waitUntilReady(timeoutMs = 15_000)
                            }
                        }
                        if (got == null) delay(250)
                    }
                }
                val sec = got ?: throw ScsiException("READ CD failed at LBA ${lba + i}: ${lastErr?.message}")
                sec.copyInto(out, i * RawSector.SIZE)
            }
            return out
        }
        throw ScsiException("READ CD failed at LBA $lba: ${lastErr?.message}")
    }

    private data class SubQInfo(val ctrl: Int, val tno: Int, val idx: Int, val relFrame: Int)

    private suspend fun readSubQ(lba: Int, retries: Int = 4): SubQInfo {
        var lastErr: Exception? = null
        repeat(retries) {
            currentCoroutineContext().ensureActive()
            try {
                val data = drive.readRawWithQ(lba, 1)
                if (data.size == OpticalDrive.RAW_WITH_Q_SIZE) {
                    val o = RawSector.SIZE
                    val ctrl = (data[o].toInt() and 0xFF) ushr 4
                    val tno = bcd(data[o + 1])
                    val idx = bcd(data[o + 2])
                    val rm = bcd(data[o + 3])
                    val rs = bcd(data[o + 4])
                    val rf = bcd(data[o + 5])
                    return SubQInfo(ctrl, tno, idx, (rm * 60 + rs) * 75 + rf)
                }
            } catch (e: ScsiCheckConditionException) {
                lastErr = e
            }
            delay(250)
        }
        throw ScsiException("Subcode-Q read failed at LBA $lba: ${lastErr?.message}")
    }

    internal suspend fun discoverHdTracks(): List<GdTrackInfo> {
        val found = mutableMapOf<Int, Pair<Int, Int>>() // tno -> (ctrl, approxStartLba)

        suspend fun probe(lba: Int): SubQInfo {
            val q = readSubQ(lba)
            if (q.tno >= 3 && q.idx == 1 && q.tno !in found) {
                found[q.tno] = q.ctrl to (lba - q.relFrame)
            }
            return q
        }

        val qLo = probe(HD_START_LBA)
        val qHi = probe(NINETY_FIVE_MIN_ANCHOR)

        suspend fun search(lo: Int, tnoLo: Int, hi: Int, tnoHi: Int) {
            currentCoroutineContext().ensureActive()
            if (tnoLo == tnoHi || hi - lo <= 150) return
            val mid = (lo + hi) / 2
            val qMid = probe(mid)
            if (qMid.tno != tnoLo) search(lo, tnoLo, mid, qMid.tno)
            if (qMid.tno != tnoHi) search(mid, qMid.tno, hi, tnoHi)
        }

        search(HD_START_LBA, qLo.tno, NINETY_FIVE_MIN_ANCHOR, qHi.tno)

        val tnos = found.keys.sorted()
        val refined = mutableMapOf<Int, Pair<Int, Int>>()
        for (tno in tnos) {
            var (ctrl, startLba) = found.getValue(tno)
            for (cand in maxOf(HD_START_LBA, startLba - 2)..(startLba + 2)) {
                val q = readSubQ(cand)
                if (q.tno == tno && q.idx == 1 && q.relFrame == 0) {
                    ctrl = q.ctrl
                    startLba = cand
                    break
                }
            }
            refined[tno] = ctrl to startLba
        }

        return tnos.mapIndexed { i, tno ->
            val (ctrl, startLba) = refined.getValue(tno)
            val endLba = if (i + 1 < tnos.size) {
                val (nextCtrl, nextStart) = refined.getValue(tnos[i + 1])
                val gap = if ((ctrl and 4) != (nextCtrl and 4)) 150 else 0
                nextStart - gap - 1
            } else {
                HD_END_LBA
            }
            GdTrackInfo(tno, ctrl, startLba, endLba)
        }
    }

    // ---- ZERO-0xF1 Outer Streamer ----

    private fun queryWptrNoF1(): Int {
        transport.execute(Cdb.vendor5C(subOp = 1), 0, timeoutMs = 5_000)
        val raw = readSdram(MARK_OFF + 0x10, 16)
        return readU32Le(raw, 0x0C) and 0x7FF
    }

    private fun issueD1(slot: Int) {
        transport.execute(Cdb.vendor5C(subOp = 0, arg0 = slot and 0xFF), 0, timeoutMs = 5_000)
    }

    private fun readSlotRange(startSlot: Int, endSlotExcl: Int): List<ByteArray> {
        if (endSlotExcl <= startSlot) return emptyList()
        val rawStart = startSlot * SLOT_STRIDE
        val rawEnd = (endSlotExcl - 1) * SLOT_STRIDE + RawSector.SIZE
        val aStart = rawStart and 0xF.inv()
        val aEnd = (rawEnd + 15) and 0xF.inv()
        val buf = readSdram(aStart, aEnd - aStart)
        val out = ArrayList<ByteArray>(endSlotExcl - startSlot)
        for (s in startSlot until endSlotExcl) {
            val o = s * SLOT_STRIDE - aStart
            if (hasSyncAt(buf, o)) {
                out += buf.copyOfRange(o, o + RawSector.SIZE)
            }
        }
        return out
    }

    private fun readNewSlots(fromSlot: Int, toSlot: Int): List<ByteArray> {
        if (fromSlot == toSlot) return emptyList()
        return if (fromSlot < toSlot) {
            readSlotRange(fromSlot, toSlot)
        } else {
            readSlotRange(fromSlot, RING_SLOTS) + readSlotRange(0, toSlot)
        }
    }

    private suspend fun runOuterStreamPass(
        raf: RandomAccessFile,
        trackStartLba: Int,
        trackEndLba: Int,
        seen: BooleanArray,
        onCaptured: (Int) -> Unit,
    ): Pair<Int, Int> {
        val streamStartF = SWITCH_LBA + 150
        val streamEndF = trackEndLba + 150
        val streamTotal = seen.size
        var totalUnique = seen.count { it }
        var maxFrameSeen = 0
        var maxDelta = 0
        var lastAdv = System.nanoTime()

        var wptr = queryWptrNoF1()
        var cursor = (wptr - 32 + RING_SLOTS) % RING_SLOTS
        issueD1((wptr - 4 + RING_SLOTS) % RING_SLOTS)

        while (true) {
            currentCoroutineContext().ensureActive()
            delay(pollDelayMs)
            wptr = queryWptrNoF1()
            val delta = (wptr - cursor + RING_SLOTS) % RING_SLOTS
            if (delta > 0) {
                if (delta > maxDelta) maxDelta = delta
                val sectors = readNewSlots(cursor, wptr)
                cursor = wptr
                issueD1((wptr - 4 + RING_SLOTS) % RING_SLOTS)
                lastAdv = System.nanoTime()
                for (sec in sectors) {
                    val fr = msfBytesToFrame(sec, 12) ?: continue
                    if (fr > maxFrameSeen) maxFrameSeen = fr
                    if (fr in streamStartF..streamEndF) {
                        val idx = fr - streamStartF
                        if (!seen[idx]) {
                            seen[idx] = true
                            totalUnique++
                            raf.seek((fr - (trackStartLba + 150)).toLong() * RawSector.SIZE)
                            raf.write(sec)
                        }
                    }
                }
                onCaptured(totalUnique)
            } else if ((System.nanoTime() - lastAdv) > 2_500_000_000L) {
                break
            }

            if (totalUnique >= streamTotal || maxFrameSeen >= streamEndF + 10) {
                break
            }
        }
        return totalUnique to maxDelta
    }

    private suspend fun prestreamAndArmOuter(
        blkAa8: Int,
        origBlkAa8: ByteArray,
        patchedAa8Arm: ByteArray,
        speedKbps: Int,
    ) {
        drive.setSpeed(speedKbps)
        val anchorOk = runCatching { readCdRetry(NINETY_FIVE_MIN_ANCHOR, 8, retries = 3) }.isSuccess
        if (!anchorOk) {
            drive.setSpeed(innerSpeedKbps)
            for (w in intArrayOf(50_000, 400_000, NINETY_FIVE_MIN_ANCHOR)) {
                readCdRetry(w, if (w == 50_000) 1 else 8, retries = 6)
                if (w == 50_000) drive.setSpeed(speedKbps)
            }
        }
        writeSdram(MARK_OFF, ByteArray(96))
        try {
            writeSdram(blkAa8, patchedAa8Arm)
            transport.execute(Cdb.testUnitReady())
        } finally {
            withContext(NonCancellable) { writeSdram(blkAa8, origBlkAa8) }
        }
        var lba = ARM_AT_LBA
        while (lba < SWITCH_LBA) {
            currentCoroutineContext().ensureActive()
            val cnt = minOf(16, SWITCH_LBA - lba)
            readCdRetry(lba, cnt)
            lba += cnt
        }
    }

    private fun disarmCpubHooks(blkAa8: Int, origBlkAa8: ByteArray, patchedAa8Rest: ByteArray): Int {
        try {
            writeSdram(blkAa8, patchedAa8Rest)
            transport.execute(Cdb.testUnitReady())
        } finally {
            writeSdram(blkAa8, origBlkAa8)
        }
        return readU32Le(readSdram(MARK_OFF + 0x18, 4), 0)
    }

    companion object {
        const val HD_START_LBA = 45_000
        const val HD_END_LBA = 549_149
        const val NINETY_FIVE_MIN_ANCHOR = 427_340
        const val ARM_AT_LBA = 427_348
        const val SWITCH_LBA = 449_828
        const val LD_TAIL_PAD_SECTORS = 16

        const val SPEED_4X_KBPS = 706
        const val SPEED_8X_KBPS = 1411

        private const val RING_SLOTS = 160
        private const val SLOT_STRIDE = 0xAC8

        // Volatile SDRAM scratch layout (unused high region 0x0F4000..0x0F4FFF)
        private const val STUB_OFF = 0x0F4000
        private const val STUB_CPU = 0x80000000.toInt() + STUB_OFF
        private const val MARK_OFF = 0x0F4100
        private const val MARK_CPU = 0x88800000.toInt() + MARK_OFF
        private const val SAVE_D0_A = MARK_CPU + 0x00
        private const val CNT_660 = MARK_CPU + 0x04
        private const val CNT_C0C = MARK_CPU + 0x08
        private const val LAST_14C = MARK_CPU + 0x0C
        private const val ORIG_C0C_ST = MARK_CPU + 0x10
        private const val SAVE_D0_B = MARK_CPU + 0x14
        private const val REST_FLAG = MARK_CPU + 0x18
        private const val WPTR_OUT = MARK_CPU + 0x1C
        private const val CNT_BCC = MARK_CPU + 0x30
        private const val CNT_MSF = MARK_CPU + 0x34
        private const val SAVE_D0_C = MARK_CPU + 0x38
        private const val SAVE_D0_D = MARK_CPU + 0x3C
        private const val COPY_FLAG = MARK_CPU + 0x40
        private const val SAVE_A0 = MARK_CPU + 0x44
        private const val SAVE_A1 = MARK_CPU + 0x48
        private const val ORIG_0658 = MARK_CPU + 0x58
        private const val ORIG_065C = MARK_CPU + 0x5C

        private const val CB_OFF = 0x0F4200
        private const val CB_CPU = 0x80000000.toInt() + CB_OFF
        private const val REST_OFF = 0x0F4300
        private const val REST_CPU = 0x80000000.toInt() + REST_OFF
        private const val D1_STUB_OFF = 0x0F4400
        private const val D1_STUB_CPU = 0x88800000.toInt() + D1_STUB_OFF
        private const val BCC_OFF = 0x0F4500
        private const val BCC_CPU = 0x80000000.toInt() + BCC_OFF
        private const val MSF_OFF = 0x0F4600
        private const val MSF_CPU = 0x80000000.toInt() + MSF_OFF
        private const val COPY_OFF = 0x0F4700
        private const val COPY_CPU = 0x80000000.toInt() + COPY_OFF
        private const val MSFBLK_OFF = 0x0F4800
        private const val MSFBLK_CPU = 0x80000000.toInt() + MSFBLK_OFF
        private const val MSFBLK_LEN = 704

        private const val HOOK_AA8 = 0x0FEAA8
        private const val HOOK_BCC = 0x0FEBCC
        private const val ORIG_BCC_FN = 0x400208B2
        private const val ORIG_C0C_FN = 0x40011D75
        private const val ORIG_5FC_FN = 0x400203B0
        private const val ORIG_BD8_FN = 0x4000B82A
        private const val ORIG_BD4_FN = 0x4000BA16
        private const val ORIG_BDC_FN = 0x4000BA5D
        private const val CPUA_5C_PTR = 0x0078

        internal val TOC_SPECS = listOf(
            0x0A46C0 to 64,
            0x0AFE00 to 32,
            0x0B1380 to 32,
            0x0B1780 to 16,
        )

        fun matches(inquiry: InquiryData): Boolean =
            inquiry.vendor.equals("HL-DT-ST", ignoreCase = true) &&
                inquiry.product.equals("DVDRAM GT40N", ignoreCase = true) &&
                inquiry.revision == "1.00"

        fun writeGdiFile(file: File, tracks: List<GdTrackInfo>) {
            val sb = StringBuilder()
            sb.append(tracks.size).append("\r\n")
            for (t in tracks) {
                sb.append("${t.number} ${t.startLba} ${t.gdiControl} ${RawSector.SIZE} ${t.gdiFileName} 0\r\n")
            }
            file.writeBytes(sb.toString().toByteArray(Charsets.US_ASCII))
        }

        internal fun msfBytesToFrame(data: ByteArray, offset: Int): Int? {
            if (offset + 3 > data.size) return null
            val mm = data[offset].toInt() and 0xFF
            val ss = data[offset + 1].toInt() and 0xFF
            val ff = data[offset + 2].toInt() and 0xFF
            val mHi = mm ushr 4
            val mLo = mm and 0x0F
            val sHi = ss ushr 4
            val sLo = ss and 0x0F
            val fHi = ff ushr 4
            val fLo = ff and 0x0F
            if (mLo > 9 || sHi > 5 || sLo > 9 || fHi > 7 || fLo > 9) return null
            val f = fHi * 10 + fLo
            if (f >= 75) return null
            return ((mHi * 10 + mLo) * 60 + (sHi * 10 + sLo)) * 75 + f
        }

        private fun hasSyncAt(buf: ByteArray, offset: Int): Boolean {
            if (offset + 12 > buf.size) return false
            if (buf[offset].toInt() != 0 || buf[offset + 11].toInt() != 0) return false
            for (i in 1..10) if (buf[offset + i] != 0xFF.toByte()) return false
            return true
        }

        private fun bcd(b: Byte): Int {
            val v = b.toInt() and 0xFF
            return (v ushr 4) * 10 + (v and 0x0F)
        }

        private fun sha1Hex(data: ByteArray): String =
            MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(it) }

        internal fun readU32Le(buf: ByteArray, offset: Int): Int =
            (buf[offset].toInt() and 0xFF) or
                ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                ((buf[offset + 3].toInt() and 0xFF) shl 24)

        internal fun writeU32Le(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = value.toByte()
            buf[offset + 1] = (value ushr 8).toByte()
            buf[offset + 2] = (value ushr 16).toByte()
            buf[offset + 3] = (value ushr 24).toByte()
        }

        private fun packU32Le(value: Int) = ByteArray(4).also { writeU32Le(it, 0, value) }

        // ---- MN103S Volatile Stub Builders (1:1 port from swirlrip_gt40n.py) ----

        private class CodeBuilder {
            private val out = ByteArrayOutputStream()
            val size get() = out.size()
            fun bytes(vararg values: Int) = values.forEach { out.write(it and 0xFF) }
            fun hex(hex: String) {
                for (i in hex.indices step 2) out.write(hex.substring(i, i + 2).toInt(16))
            }
            fun u16(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }
            fun u32(v: Int) {
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF)
                out.write((v ushr 24) and 0xFF)
            }
            fun buildAligned(patch: (ByteArray) -> Unit = {}): ByteArray {
                while (out.size() % 16 != 0) out.write(0xCB)
                return out.toByteArray().also(patch)
            }
        }

        internal fun buildCpuaD1Stub(): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xF8, 0xFE, 0xFC)
            c.bytes(0x2C, 0x00, 0xF0)
            c.bytes(0x03, 0x6E, 0x13)
            c.bytes(0x03, 0x72, 0x13)
            c.bytes(0x03, 0x74, 0x13)
            c.bytes(0x03, 0x9E, 0x11)
            c.bytes(0xFC, 0xAC); c.u32(0x88000142.toInt())
            c.bytes(0xFC, 0x81); c.u32(WPTR_OUT)
            c.bytes(0x34, 0x05, 0x02)
            c.bytes(0xA0, 0x00)
            val bnePos = c.size
            c.bytes(0xC9, 0x00)
            c.bytes(0x34, 0x06, 0x02)
            val jmpPc = D1_STUB_CPU + c.size
            c.bytes(0xDC); c.u32(0x400F75DC - jmpPc)
            val donePos = c.size
            c.bytes(0xDF, 0x00, 0x04)
            return c.buildAligned { it[bnePos + 1] = (donePos - bnePos).toByte() }
        }

        internal fun buildCpubRomCopyStub(origAa8: Int, srcAddr: Int, dstUncached: Int, length: Int): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_A)
            c.bytes(0xFC, 0x80); c.u32(SAVE_A0)
            c.bytes(0x94)
            c.bytes(0xFC, 0x80); c.u32(SAVE_A1)
            c.bytes(0xFC, 0xA4); c.u32(COPY_FLAG)
            c.bytes(0xA0, 0x00)
            val bnePos = c.size
            c.bytes(0xC9, 0x00)
            c.bytes(0xFC, 0xCC); c.u32(0xCAFE704B.toInt())
            c.bytes(0xFC, 0x81); c.u32(COPY_FLAG)
            c.bytes(0xFC, 0xDD); c.u32(srcAddr)
            c.bytes(0xFC, 0xDC); c.u32(dstUncached)
            val loopPos = c.size
            c.bytes(0xF0, 0x41)
            c.bytes(0x45)
            c.bytes(0xF0, 0x50)
            c.bytes(0x41)
            c.bytes(0xFC, 0xD8); c.u32(dstUncached + length)
            val bneLoopPos = c.size
            c.bytes(0xC9, (loopPos - bneLoopPos) and 0xFF)
            val skipPos = c.size
            c.bytes(0xFC, 0xA1); c.u32(SAVE_A1)
            c.bytes(0xFC, 0xA0); c.u32(SAVE_A0)
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_A)
            val jmpPc = COPY_CPU + c.size
            c.bytes(0xDC); c.u32(origAa8 - jmpPc)
            return c.buildAligned { it[bnePos + 1] = (skipPos - bnePos).toByte() }
        }

        internal fun buildPerSectorCb(): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_B)
            c.bytes(0xFC, 0xA4); c.u32(CNT_C0C)
            c.bytes(0x40)
            c.bytes(0xFC, 0x81); c.u32(CNT_C0C)
            c.bytes(0x30); c.u16(0x014C)
            c.bytes(0xFC, 0x81); c.u32(LAST_14C)
            c.bytes(0xFC, 0xC8); c.u32(450020)
            val bcsPos = c.size
            c.bytes(0xC4, 0x00)
            c.bytes(0x2C, 0x80, 0x00)
            c.bytes(0x03); c.u16(0x015C)
            c.bytes(0x30); c.u16(0x0658)
            c.bytes(0xFC, 0xE0); c.u32(0xFFFFFFFD.toInt())
            c.bytes(0x01); c.u16(0x0658)
            c.bytes(0x30); c.u16(0x065C)
            c.bytes(0xFC, 0xE0); c.u32(0xFFFFFFFD.toInt())
            c.bytes(0x01); c.u16(0x065C)
            val skipPos = c.size
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_B)
            val jmpPc = CB_CPU + c.size
            c.bytes(0xDC); c.u32(ORIG_C0C_FN - jmpPc)
            return c.buildAligned { it[bcsPos + 1] = (skipPos - bcsPos).toByte() }
        }

        internal fun buildNo495kWrapBcc(): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_C)
            c.bytes(0xFC, 0xA4); c.u32(CNT_BCC)
            c.bytes(0x40)
            c.bytes(0xFC, 0x81); c.u32(CNT_BCC)
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_C)
            c.hex("cf20f8fefc3898e4929008f178faec0004")
            c.bytes(0xC9, 0x09)
            val pc1 = BCC_CPU + c.size
            c.bytes(0xDD); c.u32(0x4001DDC5 - pc1); c.bytes(0x00, 0x00)
            c.hex("fafcfff7cbcb9058")
            c.bytes(0x70, 0x40, 0x60)
            val pc2 = BCC_CPU + c.size
            c.bytes(0xDC); c.u32(0x400208D7 - pc2)
            return c.buildAligned()
        }

        internal fun buildIncMsfC9(): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_D)
            c.bytes(0xFC, 0xA4); c.u32(CNT_MSF)
            c.bytes(0x40)
            c.bytes(0xFC, 0x81); c.u32(CNT_MSF)
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_D)
            val rawStart = c.size
            c.hex(
                "cf20f1e23521c92ca900f8ed40c9052c9900f046a574c94304f056f045a559c9" +
                    "2404f055f04414a1c90500ca14f040f8e00fa009c908f0402807ca05f04040f0" +
                    "50ca2cf041f8e00fa009c908f0412807ca05f04140f051ca16f042f8e00fa009" +
                    "c908f0422807ca05f04240f052de2004",
            )
            return c.buildAligned { it[rawStart + 8] = 0xC9.toByte() }
        }

        internal fun buildArmViaAa8Stub(origAa8: Int): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_A)
            c.bytes(0xFC, 0xA4); c.u32(CNT_660)
            c.bytes(0xA0, 0x00)
            val bnePos = c.size
            c.bytes(0xC9, 0x00)
            c.bytes(0xFC, 0xCC); c.u32(1)
            c.bytes(0xFC, 0x81); c.u32(CNT_660)
            c.bytes(0x30); c.u16(0x0C0C)
            c.bytes(0xFC, 0x81); c.u32(ORIG_C0C_ST)
            c.bytes(0x30); c.u16(0x0658)
            c.bytes(0xFC, 0x81); c.u32(ORIG_0658)
            c.bytes(0x30); c.u16(0x065C)
            c.bytes(0xFC, 0x81); c.u32(ORIG_065C)
            c.bytes(0xFC, 0xCC); c.u32(CB_CPU)
            c.bytes(0x01); c.u16(0x0C0C)
            c.bytes(0xFC, 0xCC); c.u32(MSF_CPU)
            c.bytes(0x01); c.u16(0x05FC)
            c.bytes(0xFC, 0xCC); c.u32(MSFBLK_CPU)
            c.bytes(0x01); c.u16(0x0BD8)
            c.bytes(0xFC, 0xCC); c.u32(MSFBLK_CPU + (ORIG_BD4_FN - ORIG_BD8_FN))
            c.bytes(0x01); c.u16(0x0BD4)
            c.bytes(0xFC, 0xCC); c.u32(MSFBLK_CPU + (ORIG_BDC_FN - ORIG_BD8_FN))
            c.bytes(0x01); c.u16(0x0BDC)
            val skipPos = c.size
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_A)
            val jmpPc = STUB_CPU + c.size
            c.bytes(0xDC); c.u32(origAa8 - jmpPc)
            return c.buildAligned { it[bnePos + 1] = (skipPos - bnePos).toByte() }
        }

        internal fun buildRestoreC0cStub(origAa8: Int): ByteArray {
            val c = CodeBuilder()
            c.bytes(0xFC, 0x81); c.u32(SAVE_D0_A)
            c.bytes(0xFC, 0xA4); c.u32(REST_FLAG)
            c.bytes(0xA0, 0x00)
            val bnePos = c.size
            c.bytes(0xC9, 0x00)
            c.bytes(0xFC, 0xCC); c.u32(0xCAFE0C0C.toInt())
            c.bytes(0xFC, 0x81); c.u32(REST_FLAG)
            c.bytes(0xFC, 0xCC); c.u32(ORIG_C0C_FN)
            c.bytes(0x01); c.u16(0x0C0C)
            c.bytes(0xFC, 0xCC); c.u32(ORIG_5FC_FN)
            c.bytes(0x01); c.u16(0x05FC)
            c.bytes(0xFC, 0xCC); c.u32(ORIG_BD8_FN)
            c.bytes(0x01); c.u16(0x0BD8)
            c.bytes(0xFC, 0xCC); c.u32(ORIG_BD4_FN)
            c.bytes(0x01); c.u16(0x0BD4)
            c.bytes(0xFC, 0xCC); c.u32(ORIG_BDC_FN)
            c.bytes(0x01); c.u16(0x0BDC)
            c.bytes(0xFC, 0xA4); c.u32(ORIG_0658)
            c.bytes(0x01); c.u16(0x0658)
            c.bytes(0xFC, 0xA4); c.u32(ORIG_065C)
            c.bytes(0x01); c.u16(0x065C)
            c.bytes(0x00)
            c.bytes(0x03); c.u16(0x0C3E)
            val skipPos = c.size
            c.bytes(0xFC, 0xA4); c.u32(SAVE_D0_A)
            val jmpPc = REST_CPU + c.size
            c.bytes(0xDC); c.u32(origAa8 - jmpPc)
            return c.buildAligned { it[bnePos + 1] = (skipPos - bnePos).toByte() }
        }
    }
}
