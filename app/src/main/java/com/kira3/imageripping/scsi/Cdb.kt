package com.kira3.imageripping.scsi

/** SCSI / MMC コマンド（CDB）の組み立て。値はすべてビッグエンディアン。 */
object Cdb {
    const val TEST_UNIT_READY = 0x00
    const val REQUEST_SENSE = 0x03
    const val INQUIRY = 0x12
    const val READ_CAPACITY_10 = 0x25
    const val READ_10 = 0x28
    const val READ_TOC = 0x43
    const val GET_CONFIGURATION = 0x46
    const val READ_CD = 0xBE
    const val SET_CD_SPEED = 0xBB

    /** SET CD SPEED に渡す「ドライブの最高速」。 */
    const val SPEED_MAX = 0xFFFF

    fun testUnitReady() = ByteArray(6)

    fun requestSense(allocationLength: Int = 18) =
        ByteArray(6).apply {
            this[0] = REQUEST_SENSE.toByte()
            this[4] = allocationLength.toByte()
        }

    fun inquiry(allocationLength: Int = 96) =
        ByteArray(6).apply {
            this[0] = INQUIRY.toByte()
            this[4] = allocationLength.toByte()
        }

    fun readCapacity() = ByteArray(10).apply { this[0] = READ_CAPACITY_10.toByte() }

    /** READ TOC/PMA/ATIP、Format 0000b（トラック一覧）、LBA形式。 */
    fun readToc(allocationLength: Int = 804) =
        ByteArray(10).apply {
            this[0] = READ_TOC.toByte()
            this[6] = 1 // 開始トラック
            putShort(7, allocationLength)
        }

    /** GET CONFIGURATION（RT=10b、Feature 0000h）。ヘッダから現在のプロファイルを取るのに使う。 */
    fun getConfiguration(allocationLength: Int = 8) =
        ByteArray(10).apply {
            this[0] = GET_CONFIGURATION.toByte()
            this[1] = 0x02
            putShort(7, allocationLength)
        }

    fun read10(lba: Int, blocks: Int) =
        ByteArray(10).apply {
            this[0] = READ_10.toByte()
            putInt(2, lba)
            putShort(7, blocks)
        }

    /** READ CD の「期待するセクタ種別」。 */
    const val SECTOR_TYPE_ANY = 0
    const val SECTOR_TYPE_CDDA = 1

    /**
     * READ CD。既定はセクタ種別不問、Sync + 全ヘッダ + ユーザーデータ + EDC/ECC の2352バイト/セクタ、
     * サブチャネルなし。
     */
    fun readCd(
        lba: Int,
        blocks: Int,
        mainChannelFlags: Int = 0xF8,
        subChannel: Int = 0,
        sectorType: Int = SECTOR_TYPE_ANY,
    ) =
        ByteArray(12).apply {
            this[0] = READ_CD.toByte()
            this[1] = (sectorType shl 2).toByte()
            putInt(2, lba)
            this[6] = (blocks ushr 16).toByte()
            this[7] = (blocks ushr 8).toByte()
            this[8] = blocks.toByte()
            this[9] = mainChannelFlags.toByte()
            this[10] = subChannel.toByte()
        }

    /** SET CD SPEED。速度は kB/s（1倍速 = 176）。書き込み速度は最高速のまま。 */
    fun setCdSpeed(readKBps: Int) =
        ByteArray(12).apply {
            this[0] = SET_CD_SPEED.toByte()
            putShort(2, readKBps)
            putShort(4, SPEED_MAX)
        }

    private fun ByteArray.putShort(offset: Int, value: Int) {
        this[offset] = (value ushr 8).toByte()
        this[offset + 1] = value.toByte()
    }

    private fun ByteArray.putInt(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }
}
