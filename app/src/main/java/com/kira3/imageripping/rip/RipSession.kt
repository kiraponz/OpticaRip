package com.kira3.imageripping.rip

import com.kira3.imageripping.drive.GdRomDrivers
import com.kira3.imageripping.drive.OffsetDetector
import com.kira3.imageripping.drive.OpticalDrive
import com.kira3.imageripping.scsi.Cdb
import com.kira3.imageripping.scsi.InquiryData
import com.kira3.imageripping.scsi.Profiles
import com.kira3.imageripping.scsi.RawSector
import com.kira3.imageripping.scsi.ScsiCheckConditionException
import com.kira3.imageripping.scsi.Toc
import com.kira3.imageripping.scsi.TocEntry
import kotlinx.coroutines.CancellationException
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.kira3.imageripping.R
import com.kira3.imageripping.t

class RipException(message: String) : Exception(message)

data class RipResult(
    val name: String,
    val files: List<FileHashes>,
    val badSectors: List<Int>,
    /** Redump DATとの照合結果（DATを読み込んでいなければ null）。 */
    val redump: RedumpMatch? = null,
)

/**
 * ディスク1枚を吸い出す。CDはトラックごとのBIN + CUE（Redump形式）、DVDはISO。
 * 失敗・中止したときは作りかけのファイルを消す。
 */
class RipSession(
    private val drive: OpticalDrive,
    private val output: OutputTarget,
    private val log: (String) -> Unit,
    private val onProgress: (RipProgress) -> Unit,
    /** 書き出すファイルと同名のものが保存先にあるとき、どうするかを尋ねる。 */
    private val confirmOverwrite: suspend (conflicts: List<String>, stage: ConflictStage) -> OverwriteChoice,
    /** 吸い出したファイルを照合するDAT。読み込んでいなければ null。 */
    private val redump: RedumpIndex? = null,
    /** Redumpと一致したら、そのタイトル名でファイルを保存する。 */
    private val useRedumpNames: Boolean = false,
    /** GD-ROM 吸い出し時の一時作業ディレクトリ（未指定時は通常CD扱い）。 */
    private val tempDir: File? = null,
) {
    /** 既存のファイルを置き換えるか（ユーザーが「上書き」を選んだとき）。 */
    private var replace = false
    /**
     * 名前を吸い出し後に決めるか。Redumpの名前になるかは照合するまで分からないので、
     * 同名のファイルがあっても吸い出し前には尋ねず、仮の名前で書いておく。
     */
    private val decideNameAfterRip get() = useRedumpNames && redump?.isEmpty == false
    /** 仮の名前で書いているときの、本来の名前。 */
    private var intendedName: String? = null
    private val logText = StringBuilder()
    private var lastReport = 0L

    private fun say(line: String) {
        logText.append(line).append('\n')
        log(line)
    }

    suspend fun run(): RipResult = try {
        rip()
    } catch (e: Throwable) {
        output.deleteCreated()
        throw e
    }

    private suspend fun rip(): RipResult {
        val inquiry = drive.inquiry()
        say(t(R.string.log_drive, inquiry.vendor, inquiry.product, inquiry.revision))
        when (drive.waitUntilReady()) {
            OpticalDrive.ReadyState.READY -> Unit
            OpticalDrive.ReadyState.NO_MEDIUM -> throw RipException(t(R.string.err_no_disc))
            OpticalDrive.ReadyState.TIMEOUT -> throw RipException(t(R.string.err_drive_not_ready))
        }
        val profile = runCatching { drive.currentProfile() }.getOrNull()
        val toc = drive.readToc()
        profile?.let { say(t(R.string.log_disc, Profiles.name(it))) }

        val isCd = profile?.let { Profiles.isCd(it) } ?: ((toc.leadOut?.lba ?: Int.MAX_VALUE) < 400_000)
        return if (isCd) ripCd(toc, inquiry) else ripIso()
    }

    private suspend fun ripCd(toc: Toc, inquiry: InquiryData): RipResult {
        val firstData = toc.tracks.firstOrNull { it.isData }
        val disc = identify(firstData?.lba) { drive.readUserData(it) }
        val detectedName = detectName(disc)

        if (disc.system == DiscSystem.DREAMCAST && toc.tracks.size >= 2 && toc.tracks[0].isData && !toc.tracks[1].isData) {
            val gdDriver = GdRomDrivers.match(inquiry, drive)
            if (gdDriver != null && tempDir != null) {
                return GdRomRipSession(
                    driver = gdDriver,
                    output = output,
                    tempDir = tempDir,
                    detectedName = detectedName,
                    log = ::say,
                    onProgress = onProgress,
                    confirmOverwrite = confirmOverwrite,
                    redump = redump,
                    useRedumpNames = useRedumpNames,
                ).run()
            }
            say(t(R.string.log_gdrom_unsupported_drive))
        }

        val modes = toc.tracks.filter { it.isData }.associate { it.track to detectMode(it, toc) }
        val pregaps = toc.tracks.drop(1).associate { track -> track.track to detectPregap(track, toc) }
        val layout = DiscLayout.build(toc, pregaps, modes)
        // CDはファイルが複数になるので、ディスクごとのフォルダにまとめる
        val fileNames = { base: String ->
            layout.tracks.map { "$base/" + CueSheet.trackFileName(base, it.number, layout.tracks.size) } +
                listOf("$base/$base.cue", "$base/$base.sbi", "$base/$base.log")
        }
        val name = resolveConflicts(detectedName, fileNames)

        say("")
        layout.tracks.forEach {
            say(t(R.string.log_track_row, 
                it.number, it.cueType, it.fileStart, it.end - 1, it.sectors, it.pregap,
            ))
        }

        val shift = if (layout.tracks.any { it.isAudio }) detectOffset(firstData?.lba) else 0
        val leadOut = layout.tracks.last().end

        drive.setSpeed(Cdb.SPEED_MAX)
        val copier = SectorCopier(RawSector.SIZE, drive::readRaw, drive::setSpeed, ::say)
        // データトラックはサブチャネルも読み、Q を意図的に壊した保護（LibCrypt など）を探す
        // LibCrypt は PS1 専用なので、ほかの機種では調べない（Q の誤りを保護と取り違える）
        val isPs1 = disc.system == DiscSystem.PS1
        if (firstData != null && !isPs1) say(t(R.string.log_no_libcrypt_check))
        val scanner = if (firstData != null && isPs1 && supportsRawSub(firstData.lba + 16)) SubchannelScanner() else null
        val dataCopier = scanner?.let {
            SectorCopier(RawSector.SIZE, { lba, count -> readDataWithScan(it, lba, count) }, drive::setSpeed, ::say)
        } ?: copier
        val total = layout.totalSectors
        var done = 0L
        val startedAt = System.nanoTime()

        val hashes = layout.tracks.map { track ->
            val fileName = fileNames(name)[layout.tracks.indexOf(track)]
            say("")
            say(t(R.string.log_ripping_track, track.number, fileName))
            val hasher = Hasher()
            HashingOutputStream(output.create(fileName, replace = replace), hasher).use { out ->
                val onSectors = { count: Int ->
                    done += count
                    report(t(R.string.progress_track, track.number, layout.tracks.size), done, total, RawSector.SIZE, startedAt)
                }
                // データトラックはドライブがセクタ境界に揃えて返すので、ずらすのは音声トラックだけ
                if (track.isAudio && shift != 0) {
                    copyShifted(copier, track, shift, leadOut, out, onSectors)
                } else {
                    (if (track.isAudio) copier else dataCopier).copy(track.fileStart, track.end, out, onSectors)
                }
            }
            hasher.finish(fileName).also(::logHashes)
        }

        val protectedSectors = scanner?.let(::confirmProtection).orEmpty()
        val badSectors = (copier.badSectors + if (dataCopier !== copier) dataCopier.badSectors else emptyList()).sorted()

        return finish(name, hashes, badSectors, startedAt, fileNames) { finalName ->
            val cue = CueSheet.build(finalName, layout).toByteArray(Charsets.UTF_8)
            val cuePath = fileNames(finalName)[layout.tracks.size]
            output.create(cuePath, "application/x-cue", replace).use { it.write(cue) }
            if (protectedSectors.isNotEmpty()) {
                val sbiPath = fileNames(finalName)[layout.tracks.size + 1]
                output.create(sbiPath, replace = replace).use { it.write(SbiFile.build(protectedSectors)) }
                say(t(R.string.log_sbi_written, sbiPath.substringAfterLast('/'), protectedSectors.size))
            }
            checkCue(Hasher().apply { update(cue) }.finish(cuePath))
        }
    }

    private suspend fun ripIso(): RipResult {
        val capacity = drive.readCapacity()
        val fileNames = { base: String -> listOf("$base.iso", "$base.log") }
        val name = resolveConflicts(detectName(identify(0) { drive.read2048(it) }), fileNames)
        say(t(R.string.log_capacity, capacity.sectors))

        val copier = SectorCopier(2048, drive::read2048, drive::setSpeed, ::say, sectorsPerRead = 32)
        val fileName = "$name.iso"
        val startedAt = System.nanoTime()
        val hasher = Hasher()
        say("")
        say(t(R.string.log_ripping, fileName))
        HashingOutputStream(output.create(fileName, replace = replace), hasher).use { out ->
            var done = 0L
            copier.copy(0, capacity.sectors.toInt(), out) { count ->
                done += count
                report("ISO", done, capacity.sectors, 2048, startedAt)
            }
        }
        val hashes = listOf(hasher.finish(fileName).also(::logHashes))
        return finish(name, hashes, copier.badSectors, startedAt, fileNames)
    }

    /**
     * 照合し、必要ならRedumpの名前に変えてから、[writeExtra]（CUEなど）とログを書いて確定する。
     * @param fileNames 名前から、書き出すファイル名の一覧を作る。先頭は [hashes] と同じ順のイメージファイル
     */
    private suspend fun finish(
        name: String,
        hashes: List<FileHashes>,
        bad: List<Int>,
        startedAt: Long,
        fileNames: (String) -> List<String>,
        writeExtra: (String) -> Unit = {},
    ): RipResult {
        val seconds = (System.nanoTime() - startedAt) / 1e9
        say("")
        say(t(R.string.log_done_time, seconds.toInt() / 60, seconds.toInt() % 60))
        if (bad.isEmpty()) {
            say(t(R.string.log_no_read_errors))
        } else {
            say(t(R.string.log_bad_sectors, bad.size, bad.take(20).joinToString(), if (bad.size > 20) " …" else ""))
        }
        val match = verify(hashes)
        var finalName = if (match is RedumpMatch.Verified && bad.isEmpty()) applyRedumpName(name, match, hashes, fileNames) else name
        val intended = intendedName
        if (finalName == name && intended != null) finalName = settleIntendedName(name, intended, hashes, fileNames)
        writeExtra(finalName)
        // text/plain だと保存先によっては .txt が付け足されるので octet-stream にする
        output.create(fileNames(finalName).last(), replace = replace).use { it.write(logText.toString().toByteArray()) }
        output.commit()
        return RipResult(finalName, hashes, bad, match)
    }

    /** Redumpのタイトル名でファイル名を付け直す。変えなかった場合は元の名前を返す。 */
    private suspend fun applyRedumpName(
        name: String,
        match: RedumpMatch.Verified,
        hashes: List<FileHashes>,
        fileNames: (String) -> List<String>,
    ): String {
        if (!useRedumpNames) return name
        var base = GameId.sanitize(match.game)
        if (base.isBlank() || base == name) return name
        // Redumpのファイル名がこちらの命名規則（"タイトル (Track N).bin" など）と同じときだけ変える
        val expected = fileNames(base)
        val redumpNames = redump?.trackNames(match) ?: return name
        if (hashes.indices.any { redumpNames[it] != expected[it].substringAfterLast('/') }) {
            say(t(R.string.log_redump_name_format, redumpNames.joinToString()))
            return name
        }
        var replaceExisting = false
        val conflicts = expected.filter(output::exists)
        if (conflicts.isNotEmpty()) {
            say(t(R.string.log_redump_name_exists, conflicts.joinToString()))
            when (confirmOverwrite(conflicts, ConflictStage.REDUMP_NAME)) {
                OverwriteChoice.OVERWRITE -> {
                    say(t(R.string.log_will_overwrite))
                    replaceExisting = true
                }
                OverwriteChoice.RENAME -> base = availableName(base, fileNames, output::exists)
                OverwriteChoice.CANCEL -> {
                    say(t(R.string.log_keep_name))
                    return name
                }
            }
        }
        hashes.forEachIndexed { i, file -> output.rename(file.fileName, fileNames(base)[i], replaceExisting) }
        replace = replaceExisting
        say(t(R.string.log_save_redump_name, base))
        return base
    }

    /** 仮の名前 [temporary] で書いたファイルを、本来の名前 [intended] にするか尋ねる。 */
    private suspend fun settleIntendedName(
        temporary: String,
        intended: String,
        hashes: List<FileHashes>,
        fileNames: (String) -> List<String>,
    ): String {
        val conflicts = fileNames(intended).filter(output::exists)
        val overwrite = conflicts.isEmpty() || run {
            say(t(R.string.log_conflict, conflicts.joinToString()))
            confirmOverwrite(conflicts, ConflictStage.AFTER_RIP) == OverwriteChoice.OVERWRITE
        }
        if (!overwrite) {
            say(t(R.string.log_save_as, temporary))
            return temporary
        }
        if (conflicts.isNotEmpty()) say(t(R.string.log_will_overwrite))
        hashes.forEachIndexed { i, file -> output.rename(file.fileName, fileNames(intended)[i], replace = true) }
        replace = true
        return intended
    }

    /** CUEもRedumpに載っているものと同じか確かめる（名前を変えたときだけ一致しうる）。 */
    private fun checkCue(cue: FileHashes) {
        val index = redump?.takeUnless { it.isEmpty } ?: return
        if (index.lookup(cue) != null) say(t(R.string.log_cue_match, cue.fileName))
    }

    private fun verify(hashes: List<FileHashes>): RedumpMatch? {
        val index = redump?.takeUnless { it.isEmpty } ?: return null
        say("")
        return index.report(hashes, ::say)
    }

    /**
     * 音声トラックを [shiftBytes] だけずらして書く。ずれた分だけ前後のセクタも読み、
     * ディスクの範囲外（LBA 0 より前、リードアウト以降）はゼロで埋める。
     */
    private suspend fun copyShifted(
        copier: SectorCopier,
        track: TrackLayout,
        shiftBytes: Int,
        leadOut: Int,
        out: java.io.OutputStream,
        onSectors: (Int) -> Unit,
    ) {
        val sectorShift = Math.floorDiv(shiftBytes, RawSector.SIZE)
        val byteShift = Math.floorMod(shiftBytes, RawSector.SIZE)
        val readStart = track.fileStart + sectorShift
        val readEnd = track.end + sectorShift + if (byteShift > 0) 1 else 0
        val window = WindowOutputStream(out, byteShift.toLong(), track.sectors.toLong() * RawSector.SIZE)
        if (readStart < 0) window.write(ByteArray(-readStart * RawSector.SIZE))
        val mainEnd = minOf(readEnd, leadOut)
        copier.copy(maxOf(readStart, 0), mainEnd, window, onSectors)
        // 正のオフセットだと、最後のトラックの末尾がリードアウトにはみ出す。そこにも音声が入っているので読めるだけ読む
        if (readEnd > mainEnd) window.write(readPastLeadOut(mainEnd, readEnd))
        window.padToEnd()
    }

    /**
     * [from]〜[end] のうちリードアウト側のセクタを読む。読めなければ空を返し、呼び出し側でゼロ埋めされる。
     * 直接読めないドライブでも、手前から読み始めてリードアウトをまたぐと通ることがあるので両方試す。
     */
    private fun readPastLeadOut(from: Int, end: Int): ByteArray {
        val count = end - from
        val size = count * RawSector.SIZE
        var lastError: ScsiCheckConditionException? = null
        for (back in 0..1) {
            try {
                val data = drive.readRaw(from - back, count + back)
                if (data.size == size + back * RawSector.SIZE) return data.copyOfRange(back * RawSector.SIZE, data.size)
            } catch (e: ScsiCheckConditionException) {
                lastError = e
            }
        }
        say(t(R.string.log_no_leadout_read, count, lastError?.sense))
        say(t(R.string.log_leadout_note))
        return ByteArray(0)
    }

    private fun supportsRawSub(lba: Int): Boolean {
        val ok = runCatching { drive.readRawWithSub(lba).size == OpticalDrive.RAW_WITH_SUB_SIZE }.getOrDefault(false)
        if (!ok) say(t(R.string.log_no_subchannel))
        return ok
    }

    /** データトラックをサブチャネル付きで読み、Q を [scanner] に渡してから 2352バイトずつのデータだけを返す。 */
    private fun readDataWithScan(scanner: SubchannelScanner, lba: Int, count: Int): ByteArray {
        val data = drive.readRawWithSub(lba, count)
        val stride = OpticalDrive.RAW_WITH_SUB_SIZE
        if (data.size != count * stride) return ByteArray(0) // 長さが合わなければ読めなかった扱い（再試行される）
        scanner.feed(lba, count, data, stride, RawSector.SIZE)
        val main = ByteArray(count * RawSector.SIZE)
        for (i in 0 until count) System.arraycopy(data, i * stride, main, i * RawSector.SIZE, RawSector.SIZE)
        return main
    }

    /** 候補を読み直して、サブチャネル保護のセクタを確定する。 */
    private fun confirmProtection(scanner: SubchannelScanner): List<SubchannelScanner.Suspect> {
        say("")
        if (scanner.suspectCount == 0) {
            say(t(R.string.log_subch_none))
            return emptyList()
        }
        if (scanner.suspectCount > MAX_SUSPECTS) {
            say(t(R.string.log_subch_too_many, scanner.suspectCount))
            return emptyList()
        }
        say(t(R.string.log_subch_recheck, scanner.suspectCount))
        val confirmed = scanner.confirm({ lba, count ->
            runCatching {
                val data = drive.readRawWithSub(maxOf(lba, 0), count)
                ByteArray(data.size / OpticalDrive.RAW_WITH_SUB_SIZE * RawSubQ.SIZE).also { sub ->
                    for (i in 0 until sub.size / RawSubQ.SIZE) {
                        System.arraycopy(data, i * OpticalDrive.RAW_WITH_SUB_SIZE + RawSector.SIZE, sub, i * RawSubQ.SIZE, RawSubQ.SIZE)
                    }
                }
            }.getOrNull()?.takeIf { lba >= 0 }
        })
        if (confirmed.isEmpty()) {
            say(t(R.string.log_subch_none_errors, scanner.suspectCount))
        } else {
            say(t(R.string.log_subch_found, confirmed.size))
            say("  " + confirmed.joinToString(" ") { SbiFile.msfText(it.lba) })
            val transient = scanner.suspectCount - confirmed.size
            if (transient > 0) say(t(R.string.log_subch_transient, transient))
        }
        return confirmed
    }

    private fun detectOffset(dataLba: Int?): Int {
        if (dataLba == null) {
            say(t(R.string.log_no_data_track))
            return 0
        }
        return when (val result = OffsetDetector.detect(drive.transport, dataLba + 16)) {
            is OffsetDetector.Result.Detected -> {
                say(t(R.string.log_offset, result.samples))
                result.shiftBytes
            }
            is OffsetDetector.Result.Failed -> {
                say(t(R.string.log_offset_fail, result.reason))
                0
            }
        }
    }

    /** 同名のファイルがあればユーザーに尋ね、使う名前を返す（上書きなら [replace] を立てる）。 */
    private suspend fun resolveConflicts(name: String, fileNames: (String) -> List<String>): String {
        val conflicts = fileNames(name).filter(output::exists)
        if (conflicts.isEmpty()) return name
        if (decideNameAfterRip) {
            val temporary = availableName(name, fileNames, output::exists)
            say(t(R.string.log_conflict_temp, temporary))
            intendedName = name
            return temporary
        }
        say(t(R.string.log_conflict, conflicts.joinToString()))
        return when (confirmOverwrite(conflicts, ConflictStage.BEFORE_RIP)) {
            OverwriteChoice.OVERWRITE -> {
                say(t(R.string.log_overwrite_on_success))
                replace = true
                name
            }
            OverwriteChoice.RENAME -> availableName(name, fileNames, output::exists).also { say(t(R.string.log_save_as, it)) }
            OverwriteChoice.CANCEL -> throw CancellationException(t(R.string.err_cancel_conflict))
        }
    }

    private fun identify(dataStart: Int?, readUserData: (Int) -> ByteArray): DiscId {
        val disc = dataStart?.let { runCatching { GameId.identify(it, readUserData) }.getOrNull() } ?: DiscId(null, null)
        say(t(R.string.log_system, disc.system?.label ?: t(R.string.unknown_value)))
        return disc
    }

    private fun detectName(disc: DiscId): String {
        val id = disc.name
        val name = id?.let(GameId::sanitize)?.ifBlank { null }
            ?: "disc_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        say(t(R.string.log_name, name, if (id == null) t(R.string.log_no_serial) else ""))
        return name
    }

    private fun detectMode(track: TocEntry, toc: Toc): Int {
        // 1トラック目の先頭16セクタはシステム領域なので、PVDのある位置で調べる
        val probe = if (track == toc.tracks.first()) track.lba + 16 else track.lba
        val mode = runCatching { RawSector.mode(drive.readRaw(probe)) }.getOrNull()
        if (mode != 1 && mode != 2) {
            say(t(R.string.log_mode_unknown, track.track))
            return 1
        }
        return mode
    }

    private fun detectPregap(track: TocEntry, toc: Toc): Int {
        val previous = toc.tracks[toc.tracks.indexOf(track) - 1]
        val from = maxOf(track.lba - Pregap.PROBE_SECTORS, previous.lba)
        val frames = mutableListOf<SubQ>()
        var lba = from
        while (lba < track.lba) {
            val count = minOf(25, track.lba - lba)
            try {
                val data = drive.readRawWithQ(lba, count)
                for (i in 0 until data.size / OpticalDrive.RAW_WITH_Q_SIZE) {
                    frames += SubQ.parse(data, i * OpticalDrive.RAW_WITH_Q_SIZE + RawSector.SIZE)
                }
            } catch (e: ScsiCheckConditionException) {
                // トラック境界をまたぐと読めないドライブがある。読めた分だけで判定する
            }
            lba += count
        }
        Pregap.detect(track.track, track.lba, frames)?.let { return it }
        val guess = Pregap.fallback(previous.isData, !track.isData)
        say(t(R.string.log_pregap_guess, track.track, guess))
        return guess
    }

    private fun report(label: String, done: Long, total: Long, sectorSize: Int, startedAt: Long) {
        val now = System.nanoTime()
        if (now - lastReport < 200_000_000 && done < total) return
        lastReport = now
        val seconds = (now - startedAt) / 1e9
        onProgress(RipProgress(label, done, total, seconds, done * sectorSize / seconds.coerceAtLeast(0.001)))
    }

    private fun logHashes(hashes: FileHashes) {
        say(t(R.string.log_size, hashes.size))
        say("  CRC32  ${hashes.crc32}")
        say("  MD5    ${hashes.md5}")
        say("  SHA-1  ${hashes.sha1}")
    }

    companion object {
        /** これより多くの Q が壊れていたら、保護ではなくドライブの問題とみなす。 */
        private const val MAX_SUSPECTS = 1000
    }
}
