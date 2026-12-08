package com.fujilink.data.transport

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.UsbBulkIo
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AndroidUsbTransport private constructor(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val endpoints: Endpoints,
) : UsbBulkIo {
    private val closed = AtomicBoolean()

    override suspend fun read(buffer: ByteArray, timeoutMs: Int): Int = transfer {
        // The core USB framer owns the 16 KiB receive buffer and consumes zero-length packets.
        connection.bulkTransfer(endpoints.input, buffer, buffer.size, timeoutMs)
    }

    override suspend fun write(bytes: ByteArray, offset: Int, timeoutMs: Int): Int = transfer {
        connection.bulkTransfer(endpoints.output, bytes, offset, bytes.size - offset, timeoutMs)
    }

    private suspend fun transfer(block: () -> Int): Int = withContext(Dispatchers.IO) {
        if (closed.get()) throw ProtocolFailure(FailureReason.USB_DISCONNECTED)
        try {
            block().also { if (it < 0) throw usbFault() }
        } catch (_: SecurityException) {
            throw ProtocolFailure(FailureReason.USB_DENIED)
        } catch (_: IllegalArgumentException) {
            throw usbFault()
        }
    }

    private fun usbFault(): ProtocolFailure = ProtocolFailure(
        if (attached(manager, device)) FailureReason.USB_IO else FailureReason.USB_DISCONNECTED,
    )

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            connection.releaseInterface(endpoints.iface)
        } finally {
            connection.close()
        }
    }

    private data class Endpoints(val iface: UsbInterface, val input: UsbEndpoint, val output: UsbEndpoint)

    companion object {
        private const val FUJIFILM_VENDOR = 0x04CB

        fun cameras(context: Context): List<UsbDevice> =
            context.getSystemService(UsbManager::class.java)?.deviceList?.values.orEmpty()
                .filter { endpoints(it) != null }

        fun open(context: Context, device: UsbDevice): AndroidUsbTransport {
            val manager = context.getSystemService(UsbManager::class.java)
                ?: throw ProtocolFailure(FailureReason.USB_NOT_FOUND)
            if (!attached(manager, device)) throw ProtocolFailure(FailureReason.USB_DISCONNECTED)
            val endpoints = endpoints(device) ?: throw ProtocolFailure(FailureReason.USB_NOT_FOUND)
            try {
                if (!manager.hasPermission(device)) throw ProtocolFailure(FailureReason.USB_DENIED)
                val connection = manager.openDevice(device) ?: throw ProtocolFailure(FailureReason.USB_IO)
                try {
                    if (!connection.claimInterface(endpoints.iface, true)) {
                        throw ProtocolFailure(FailureReason.USB_IO)
                    }
                    return AndroidUsbTransport(manager, device, connection, endpoints)
                } catch (failure: Throwable) {
                    runCatching { connection.close() }
                    throw failure
                }
            } catch (_: SecurityException) {
                throw ProtocolFailure(FailureReason.USB_DENIED)
            }
        }

        private fun attached(manager: UsbManager, device: UsbDevice): Boolean =
            manager.deviceList[device.deviceName]?.deviceId == device.deviceId

        private fun endpoints(device: UsbDevice): Endpoints? {
            if (device.vendorId != FUJIFILM_VENDOR) return null
            for (index in 0 until device.interfaceCount) {
                val iface = device.getInterface(index)
                if (iface.interfaceClass != UsbConstants.USB_CLASS_STILL_IMAGE) continue
                val bulk = (0 until iface.endpointCount).map(iface::getEndpoint)
                    .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                val input = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_IN }
                val output = bulk.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
                if (input != null && output != null) return Endpoints(iface, input, output)
            }
            return null
        }
    }
}
