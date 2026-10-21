package com.kira3.imageripping.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface

/** バルクIN/OUTの1組。Bulk-Only Transport のロジックを実機なしでテストするために切り出している。 */
interface BulkPipe {
    /** 送信したバイト数。失敗（STALL含む）なら負数。 */
    fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    /** 受信したバイト数。失敗（STALL含む）なら負数。 */
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int

    fun clearHaltIn()
    fun clearHaltOut()

    /** Bulk-Only Mass Storage Reset（クラスリクエスト）。 */
    fun resetDevice()

    /** 1回の read で要求する最大バイト数。 */
    val maxTransferSize: Int

    /** バルクINの最大パケットサイズ。 */
    val maxPacketSize: Int
}

class UsbBulkPipe(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val endpointIn: UsbEndpoint,
    private val endpointOut: UsbEndpoint,
) : BulkPipe {

    // 1回のbulkTransferごとにカーネルが連続メモリを確保する。32KBを超えると断片化で確保に失敗することがあり、
    // データフェーズの途中で転送が壊れるので、16KBずつ受け取る
    override val maxTransferSize = 16 * 1024
    override val maxPacketSize get() = endpointIn.maxPacketSize

    override fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) =
        connection.bulkTransfer(endpointOut, buffer, offset, length, timeoutMs)

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int) =
        connection.bulkTransfer(endpointIn, buffer, offset, length, timeoutMs)

    override fun clearHaltIn() = clearHalt(endpointIn)
    override fun clearHaltOut() = clearHalt(endpointOut)

    // UsbDeviceConnection に clearHalt の公開APIがないので CLEAR_FEATURE(ENDPOINT_HALT) を直接送る
    private fun clearHalt(endpoint: UsbEndpoint) {
        connection.controlTransfer(0x02, 0x01, 0, endpoint.address, null, 0, 1_000)
    }

    override fun resetDevice() {
        connection.controlTransfer(0x21, 0xFF, 0, usbInterface.id, null, 0, 1_000)
    }
}
