package com.fujilink.core.protocol.ptp

import java.io.Closeable

/** One exclusive byte stream per session. Adapters enforce the supplied I/O deadlines. */
interface PtpByteTransport : Closeable {
    val localIpv4: UInt get() = 0u

    suspend fun writeAll(bytes: ByteArray, timeoutMs: Int)

    /** Report each underlying positive-length receive with its monotonic timestamp. */
    suspend fun readExact(
        length: Int,
        timeoutMs: Int,
        onReceive: (Long) -> Unit = {},
    ): ByteArray
}
