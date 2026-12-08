package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.firewall.ReadOnlyPtpFirewall
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Accessed only while the owning card session holds its wire mutex. */
internal class PtpChannel(
    private val transport: PtpByteTransport,
    initialTid: UInt,
    private val clock: TimeSource,
    private val wifi: Boolean,
) {
    private var nextTid = initialTid.toLong()
    private var df28: ByteArray? = null
    private var lastExchange = clock.markNow()
    val idleMs: Long get() = lastExchange.elapsedNow().inWholeMilliseconds
    var desynchronized = false
        private set

    suspend fun transact(
        opcode: Int,
        params: List<UInt> = emptyList(),
        out: ByteArray? = null,
        timeoutMs: Int = 10_000,
    ): PtpReply {
        if (desynchronized) throw ProtocolFailure(FailureReason.SESSION_LOST)
        currentCoroutineContext().ensureActive()
        val request = request(opcode, params, out)
        val start = System.nanoTime()
        val deadline = start + timeoutMs * 1_000_000L
        try {
            transport.writeAll(request.bytes, timeoutMs)
            return receive(opcode, params, request.tid, start, deadline)
        } catch (error: Exception) {
            // The next read could be an answer to this transaction. Only teardown may write again.
            desynchronized = true
            throw transportError(error)
        }
    }

    /** Make a final write on an uncertain wire without consuming replies for older transactions. */
    suspend fun sendCloseAfterInterruptedExchange(timeoutMs: Int) {
        try {
            transport.writeAll(request(Op.CLOSE).bytes, timeoutMs)
        } catch (error: IOException) {
            throw transportError(error)
        }
    }

    private fun transportError(error: Exception): Exception = when (error) {
        is ProtocolFailure -> error
        is SocketTimeoutException -> ProtocolFailure(timeoutReason())
        is IOException -> ProtocolFailure(if (wifi) FailureReason.TCP_DISCONNECTED else FailureReason.USB_IO)
        else -> error
    }

    private data class Request(val tid: UInt, val bytes: ByteArray)

    private fun request(opcode: Int, params: List<UInt> = emptyList(), out: ByteArray? = null): Request {
        val payload = out?.copyOf()
        if (!ReadOnlyPtpFirewall.isAllowed(opcode, params, payload, df28)) {
            throw ProtocolFailure(FailureReason.PTP_POLICY_BLOCKED)
        }
        df28 = null
        val maxTid = UInt.MAX_VALUE.toLong()
        if (nextTid > maxTid || (nextTid == maxTid && opcode != Op.CLOSE)) {
            throw ProtocolFailure(FailureReason.SESSION_LOST)
        }
        val tid = (nextTid++).toUInt()
        val commandData = leBuffer(params.size * 4).apply { params.forEach { putInt(it.toInt()) } }.array()
        val command = ptpContainer(1, opcode, tid, commandData)
        return Request(tid, if (payload == null) command else command + ptpContainer(2, opcode, tid, payload))
    }

    private suspend fun receive(opcode: Int, params: List<UInt>, tid: UInt, start: Long, deadline: Long): PtpReply {
        val parts = mutableListOf<ByteArray>()
        var dataBytes = 0
        var firstData: Long? = null
        var lastRead: Long? = null
        var receives = 0
        var maxGap = 0.0
        fun record(at: Long) {
            lastRead?.let { maxGap = maxOf(maxGap, elapsedMs(it, at)) }
            lastRead = at
            receives++
        }
        repeat(128) {
            val headerReads = mutableListOf<Long>()
            val header = readExact(12, remaining(deadline)) { headerReads.add(it) }
            val length = header.u32(0).toLong() - 12
            val type = header.u16(4)
            val code = header.u16(6)
            if (type !in 2..4 || length !in 0..MAX_PACKET_DATA.toLong() ||
                (type != 4 && header.u32(8) != tid) ||
                (type == 2 && (code != opcode || dataBytes + length > MAX_PACKET_DATA)) ||
                (type != 2 && (length > 20 || length % 4 != 0L))
            ) throw badPacket()
            if (type == 2 && firstData == null) firstData = headerReads.firstOrNull() ?: System.nanoTime()
            if (firstData != null) headerReads.forEach(::record)
            val body = readExact(length.toInt(), remaining(deadline)) { if (firstData != null) record(it) }
            when (type) {
                2 -> {
                    parts += body
                    dataBytes += body.size
                }
                3 -> {
                    if (code !in 0x2000..0xBFFF) throw badPacket()
                    val data = combine(parts, dataBytes)
                    if (opcode == Op.GET_PROP && params.single() == Prop.VIEW_VERSION &&
                        code == PTP_OK && data.size in 1..4
                    ) df28 = data.copyOf()
                    val now = System.nanoTime()
                    lastExchange = clock.markNow()
                    val timing = PtpTiming(
                        elapsedMs(start, now), firstData?.let { elapsedMs(start, it) },
                        firstData?.let { elapsedMs(it, now) }, receives, maxGap,
                    )
                    return PtpReply(code, data, timing)
                }
            }
        }
        throw badPacket()
    }

    private fun combine(parts: List<ByteArray>, length: Int): ByteArray =
        when (parts.size) {
            0 -> byteArrayOf()
            1 -> parts.single()
            else -> ByteArray(length).also { target ->
                var offset = 0
                for (part in parts) {
                    part.copyInto(target, offset)
                    offset += part.size
                }
            }
        }

    private suspend fun readExact(length: Int, timeoutMs: Int, onReceive: (Long) -> Unit): ByteArray =
        if (length == 0) byteArrayOf()
        else transport.readExact(length, timeoutMs, onReceive).also { if (it.size != length) throw badPacket() }

    private fun remaining(deadline: Long): Int {
        val nanos = deadline - System.nanoTime()
        if (nanos <= 0) throw ProtocolFailure(timeoutReason())
        return ((nanos + 999_999) / 1_000_000).toInt()
    }

    private fun timeoutReason(): FailureReason = if (wifi) FailureReason.TCP_TIMEOUT else FailureReason.USB_IO
}

internal fun ptpContainer(type: Int, code: Int, tid: UInt, data: ByteArray = byteArrayOf()): ByteArray =
    leBuffer(12 + data.size).putInt(12 + data.size).putShort(type.toShort()).putShort(code.toShort())
        .putInt(tid.toInt()).put(data).array()
