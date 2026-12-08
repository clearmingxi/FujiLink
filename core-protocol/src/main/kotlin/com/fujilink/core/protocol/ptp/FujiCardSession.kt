package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.transfer.MediaValidation
import java.io.IOException
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed class FujiCardSession protected constructor(
    transport: PtpByteTransport,
    val profile: CameraCapabilityProfile,
    private val wifi: Boolean,
    protected val clock: TimeSource,
) {
    protected var transport: PtpByteTransport = transport
        private set
    internal var channel = newChannel(transport)
        private set
    protected val wire = Mutex()

    private var used = false
    private var finished = false
    private var transportReleased = false
    private var closeRequired = false
    private var ready = false
    private var nextPartial: Pair<UInt, Long>? = null

    private fun newChannel(transport: PtpByteTransport): PtpChannel =
        PtpChannel(transport, if (wifi) 1u else 0u, clock, wifi)

    protected fun replaceTransport(next: PtpByteTransport) {
        check(transportReleased)
        transport = next
        transportReleased = false
        channel = newChannel(next)
    }

    protected fun releaseTransport() {
        if (transportReleased) return
        transportReleased = true
        try {
            transport.close()
        } catch (failure: ProtocolFailure) {
            throw failure
        } catch (_: IOException) {
            throw ProtocolFailure(if (wifi) FailureReason.TCP_DISCONNECTED else FailureReason.USB_IO)
        }
    }

    internal suspend fun start(): List<UInt> = wire.withLock {
        check(!used) { "A camera session can only be opened once" }
        used = true
        try {
            setup()
            enumerate().also { ready = true }
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try {
                    finishOnWire()
                } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
            }
            throw error
        }
    }

    protected abstract suspend fun setup()
    protected abstract suspend fun enumerate(): List<UInt>
    protected open suspend fun enterCatalog() = Unit
    protected open suspend fun preparePartial(handle: UInt, offset: Long, length: Int) = Unit
    protected open suspend fun beforeClose() = Unit
    protected open suspend fun afterClose() = Unit
    internal open suspend fun <T> whileReady(block: suspend () -> T): T = block()

    protected suspend fun openOnWire() {
        // An interrupted Open may have reached the camera even if its reply did not reach the host.
        closeRequired = true
        val reply = channel.transact(Op.OPEN, listOf(1u))
        if (reply.code != PTP_OK) closeRequired = false
        if (!wifi && reply.code == PTP_SESSION_ALREADY_OPEN) {
            throw ProtocolFailure(FailureReason.USB_SESSION_ALREADY_OPEN, ptpCode = reply.code)
        }
        reply.checked()
    }

    suspend fun describe(handle: UInt): PtpObjectInfo = wire.withLock {
        requireOpen()
        enterCatalog()
        objectInfo(handle)
    }

    suspend fun thumbnail(handle: UInt): ByteArray = wire.withLock {
        requireOpen()
        enterCatalog()
        if (wifi) objectInfo(handle)
        invalidateCursor()
        MediaValidation.jpeg(channel.transact(Op.THUMB, listOf(handle)).checked().bytes)
    }

    suspend fun readPartial(handle: UInt, offset: Long, length: Int): PtpChunk = wire.withLock {
        requireOpen()
        require(offset in 0..UInt.MAX_VALUE.toLong() && length in 1..MAX_PACKET_DATA)
        preparePartial(handle, offset, length)
        partial(handle, offset, length)
    }

    protected fun requireOpen() {
        if (!ready || channel.desynchronized) throw ProtocolFailure(FailureReason.SESSION_LOST)
    }

    protected fun invalidateCursor() {
        nextPartial = null
    }

    protected suspend fun partial(handle: UInt, offset: Long, length: Int): PtpChunk {
        if (wifi && nextPartial != (handle to offset)) objectInfo(handle)
        invalidateCursor()
        var reply = requestPartial(handle, offset, length)
        if (wifi && offset > 0 && reply.code == PTP_INVALID_PARAMETER) {
            objectInfo(handle)
            val warmup = requestPartial(handle, 0, 512).checked()
            if (warmup.bytes.size > 512) throw badPacket()
            objectInfo(handle)
            reply = requestPartial(handle, offset, length)
        }
        reply.checked()
        if (reply.bytes.size > length) throw badPacket()
        if (wifi && reply.bytes.isNotEmpty()) nextPartial = handle to (offset + reply.bytes.size)
        return PtpChunk(reply.bytes, reply.timing)
    }

    private suspend fun requestPartial(handle: UInt, offset: Long, length: Int): PtpReply =
        channel.transact(Op.PARTIAL, listOf(handle, offset.toUInt(), length.toUInt()), timeoutMs = 30_000)

    protected suspend fun objectInfo(handle: UInt): PtpObjectInfo {
        invalidateCursor()
        return PtpObjectInfo.decode(handle, channel.transact(Op.INFO, listOf(handle)).checked().bytes, wifi, profile)
    }

    internal suspend fun finish() = withContext(NonCancellable) {
        wire.withLock { finishOnWire() }
    }

    private suspend fun finishOnWire() {
        if (finished) return
        finished = true
        ready = false
        preservingFailure(
            block = {
                if (closeRequired) {
                    preservingFailure(
                        block = { if (!channel.desynchronized) beforeClose() },
                        cleanup = {
                            if (channel.desynchronized) {
                                channel.sendCloseAfterInterruptedExchange(timeoutMs = 2_000)
                            } else {
                                channel.transact(Op.CLOSE, timeoutMs = 2_000).checked()
                                afterClose()
                            }
                        },
                    )
                }
            },
            cleanup = { releaseTransport() },
        )
    }
}

/** Owns session setup and teardown across normal returns, failures and caller cancellation. */
suspend fun <S : FujiCardSession, T> S.useSession(block: suspend S.(List<UInt>) -> T): T {
    val handles = start()
    return preservingFailure(
        block = { whileReady { block(handles) } },
        cleanup = { finish() },
    )
}

internal inline fun <T> preservingFailure(block: () -> T, cleanup: () -> Unit): T {
    var failure: Throwable? = null
    try {
        return block()
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        try {
            cleanup()
        } catch (error: Throwable) {
            if (failure == null) throw error
            if (failure !== error) failure.addSuppressed(error)
        }
    }
}
