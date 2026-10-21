package com.kira3.imageripping.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable

private const val PROTOCOL_BULK_ONLY = 0x50

/** 接続中のデバイスから Bulk-Only の Mass Storage インターフェースを持つものを探す。 */
fun UsbManager.findMassStorageDevices(): List<UsbDevice> =
    deviceList.values.filter { it.findBulkOnlyInterface() != null }

fun UsbDevice.findBulkOnlyInterface(): UsbInterface? =
    (0 until interfaceCount).map { getInterface(it) }.firstOrNull {
        it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
            it.interfaceProtocol == PROTOCOL_BULK_ONLY
    }

fun UsbDevice.describe(): String =
    "%s %s (VID=%04X PID=%04X)".format(
        manufacturerName ?: "?", productName ?: "?", vendorId, productId,
    )

/** インターフェースを専有した接続。閉じるとカーネルドライバに返す。 */
class UsbDriveConnection private constructor(
    val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    val transport: BulkOnlyTransport,
) : Closeable {

    override fun close() {
        connection.releaseInterface(usbInterface)
        connection.close()
    }

    companion object {
        fun open(manager: UsbManager, device: UsbDevice): UsbDriveConnection {
            val usbInterface = device.findBulkOnlyInterface()
                ?: error("Bulk-Only の Mass Storage インターフェースがありません")
            val endpoints = (0 until usbInterface.endpointCount).map { usbInterface.getEndpoint(it) }
                .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val endpointIn = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
                ?: error("バルクINエンドポイントがありません")
            val endpointOut = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                ?: error("バルクOUTエンドポイントがありません")

            val connection = manager.openDevice(device) ?: error("デバイスを開けませんでした（権限を確認してください）")
            // force=true でカーネルの usb-storage ドライバを切り離す
            if (!connection.claimInterface(usbInterface, true)) {
                connection.close()
                error("インターフェースを専有できませんでした")
            }
            val pipe = UsbBulkPipe(connection, usbInterface, endpointIn, endpointOut)
            return UsbDriveConnection(device, connection, usbInterface, BulkOnlyTransport(pipe))
        }

        fun UsbEndpoint.describe() = "0x%02X (maxPacket=%d)".format(address, maxPacketSize)
    }
}
