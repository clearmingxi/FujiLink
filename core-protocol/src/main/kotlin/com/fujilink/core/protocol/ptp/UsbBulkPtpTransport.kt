package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import java.io.Closeable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Byte counts from a claimed pair of bulk endpoints. A zero-byte IN transfer is a USB ZLP. */
interface UsbBulkIo : Closeable {
    suspend fun read(buffer: ByteArray, timeoutMs: Int): Int
    suspend fun write(bytes: ByteArray, offset: Int, timeoutMs: Int): Int
}

class UsbBulkPtpTransport(private val bulk: UsbBulkIo) : PtpByteTransport {
    private val buffer = ByteArray(READ_BUFFER_BYTES)
    private var start = 0
    private var end = 0

    override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
        val deadline = deadline(timeoutMs)
        var offset = 0
        while (offset < bytes.size) {
            currentCoroutineContext().ensureActive()
            val count = bulk.write(bytes, offset, remaining(deadline))
            if (count !in 1..(bytes.size - offset)) throw ProtocolFailure(FailureReason.USB_IO)
            offset += count
        }
    }

    override suspend fun readExact(length: Int, timeoutMs: Int, onReceive: (Long) -> Unit): ByteArray {
        val result = ByteArray(length)
        val deadline = deadline(timeoutMs)
        var offset = 0
        while (offset < length) {
            currentCoroutineContext().ensureActive()
            if (start == end) {
                val received = bulk.read(buffer, remaining(deadline))
                if (received !in 0..buffer.size) throw ProtocolFailure(FailureReason.USB_IO)
                if (received == 0) {
                    delay(1)
                    continue
                }
                onReceive(System.nanoTime())
                start = 0
                end = received
            }
            val copied = minOf(end - start, length - offset)
            buffer.copyInto(result, offset, start, start + copied)
            start += copied
            offset += copied
        }
        return result
    }

    override fun close() = bulk.close()

    private fun deadline(timeoutMs: Int): Long = System.nanoTime() + timeoutMs * 1_000_000L

    private fun remaining(deadline: Long): Int {
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) throw ProtocolFailure(FailureReason.USB_IO)
        return ((nanos + 999_999) / 1_000_000).toInt()
    }

    companion object {
        const val READ_BUFFER_BYTES = 16 * 1024
    }
}
