package com.kira3.imageripping.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import com.kira3.imageripping.R
import com.kira3.imageripping.t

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
                ?: error(t(R.string.err_no_bot))
            val endpoints = (0 until usbInterface.endpointCount).map { usbInterface.getEndpoint(it) }
                .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val endpointIn = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
                ?: error(t(R.string.err_no_bulk_in))
            val endpointOut = endpoints.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                ?: error(t(R.string.err_no_bulk_out))

            val connection = manager.openDevice(device) ?: error(t(R.string.err_open_device))
            // force=true でカーネルの usb-storage ドライバを切り離す
            if (!connection.claimInterface(usbInterface, true)) {
                connection.close()
                error(t(R.string.err_claim))
            }
            val pipe = UsbBulkPipe(connection, usbInterface, endpointIn, endpointOut)
            return UsbDriveConnection(device, connection, usbInterface, BulkOnlyTransport(pipe))
        }

        fun UsbEndpoint.describe() = "0x%02X (maxPacket=%d)".format(address, maxPacketSize)
    }
}
