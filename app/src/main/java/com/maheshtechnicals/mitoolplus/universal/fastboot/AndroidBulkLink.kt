package com.maheshtechnicals.mitoolplus.universal.fastboot

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint

/** [BulkLink] over a real USB interface. Always uses the 4-argument zero-offset `bulkTransfer`. */
internal class AndroidBulkLink(
    private val connection: UsbDeviceConnection,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint
) : BulkLink {
    override val outMaxPacket: Int get() = outEndpoint.maxPacketSize
    override val inMaxPacket: Int get() = inEndpoint.maxPacketSize
    override fun bulkOut(buffer: ByteArray, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(outEndpoint, buffer, length, timeoutMs)
    override fun bulkIn(buffer: ByteArray, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(inEndpoint, buffer, length, timeoutMs)
}
