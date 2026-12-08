package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.transfer.MediaValidation
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class FujiWifiSession(
    transport: PtpByteTransport,
    profile: CameraCapabilityProfile = CameraCapabilityProfile(),
    private val clientName: String = FujiBleWorkflow.CLIENT_NAME,
    clock: TimeSource = TimeSource.Monotonic,
    private val reopenTransport: (suspend () -> PtpByteTransport)? = null,
) : FujiCardSession(transport, profile, wifi = true, clock = clock) {
    private enum class Mode { UNKNOWN, CATALOG, ORIGINAL, PREVIEW }

    private var mode = Mode.UNKNOWN
    private var preparedHandles = emptySet<UInt>()
    internal var runHeartbeat: suspend (suspend () -> Unit) -> Unit = { command -> command() }

    override suspend fun setup() {
        exchangeInit()
        delay(50)
        openOnWire()
        waitForApproval()

        for (prop in listOf(0xDF22u, 0xDF25u, 0xDF21u, 0xDF24u)) {
            channel.transact(Op.GET_PROP, listOf(prop))
        }
        set(Prop.CLIENT_STATE, 20)
        // The firewall allows DF28 only as a byte-for-byte echo of the immediately preceding read.
        setProperty(Prop.VIEW_VERSION) { get(Prop.VIEW_VERSION) }
        enterCatalog()
        channel.transact(Op.STORAGE_IDS)

        val extensionHandle = listOf(0x1000_0001u)
        val extensionInfo = transactReady(0x9054, extensionHandle, maxWaitMs = 1_000)
        transactReady(0x9055, extensionHandle, maxWaitMs = 500)
        val searchMode = transactReady(0x9050, emptyList(), maxWaitMs = 8_000)
        if (searchMode.code == PTP_OK && extensionInfo.code != PTP_OK) {
            transactReady(0x9054, extensionHandle, maxWaitMs = 1_000)
            transactReady(0x9055, extensionHandle, maxWaitMs = 500)
        }
        channel.transact(Op.GET_PROP, listOf(0xD22Bu))
        transactReady(0x9053, listOf(0u, 30_000u), maxWaitMs = 3_000)
    }

    private suspend fun waitForApproval() {
        val start = clock.markNow()
        while (true) {
            val remaining = APPROVAL_MS - start.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) throw ProtocolFailure(FailureReason.CAMERA_APPROVAL_TIMEOUT)
            val events = decodeEvents(get(Prop.EVENTS, timeoutMs = minOf(10_000, remaining).toInt()))
            if ((events[Prop.CAMERA_STATE] ?: 0u) != 0u) return
            delay(minOf(300, remaining))
        }
    }

    override suspend fun enumerate(): List<UInt> {
        val countReply = transactReady(Op.GET_PROP, listOf(Prop.OBJECT_COUNT), maxWaitMs = 1_500)
        val handlesReply = transactReady(Op.GET_PROP, listOf(Prop.OBJECT_HANDLES), maxWaitMs = 1_500).checked()
        val count = if (countReply.code == PTP_OK) countReply.bytes.smallUInt().toLong() else null
        if (count == 0L && handlesReply.bytes.isEmpty()) return emptyList()
        val handles = decodeHandles(handlesReply.bytes)
        if (count != null && count != handles.size.toLong()) throw badPacket()
        if (handles.isEmpty()) countReply.checked()
        return handles.sorted()
    }

    suspend fun refreshCatalog(): List<UInt> = wire.withLock {
        requireOpen()
        enterCatalog()
        invalidateCursor()
        enumerate()
    }

    /** Returns refreshed original-file metadata for the distinct handles selected by the caller. */
    suspend fun startOriginalReads(selectedHandles: Collection<UInt>): Map<UInt, PtpObjectInfo> = wire.withLock {
        requireOpen()
        val selected = selectedHandles.toSet()
        preparedHandles = emptySet()
        if (selected.isEmpty()) {
            enterCatalog()
            return@withLock emptyMap()
        }
        enterOriginal()
        val originals = selected.associateWith { handle ->
            objectInfo(handle).also { info ->
                val kind = info.kind
                if (info.isFolder || kind == null || !profile.supportsWifiOriginal(kind)) {
                    throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)
                }
            }
        }
        preparedHandles = selected
        originals
    }

    override suspend fun preparePartial(handle: UInt, offset: Long, length: Int) {
        if (handle !in preparedHandles) throw ProtocolFailure(FailureReason.ORIGINAL_READ_NOT_PREPARED)
        enterOriginal()
    }

    override suspend fun enterCatalog() {
        if (mode == Mode.CATALOG) return
        invalidateCursor()
        mode = Mode.UNKNOWN
        set(Prop.COMPRESSION, 0)
        set(Prop.REAL_SIZE, 0)
        mode = Mode.CATALOG
    }

    private suspend fun enterOriginal() {
        if (mode == Mode.ORIGINAL) return
        invalidateCursor()
        mode = Mode.UNKNOWN
        set(Prop.REAL_SIZE, 1)
        set(Prop.COMPRESSION, 2)
        mode = Mode.ORIGINAL
    }

    suspend fun resizedPreview(handle: UInt, resizeRate: Int = 0): ByteArray = wire.withLock {
        requireOpen()
        require(resizeRate in 0..1)
        if (!profile.wifiResizedPreview) throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)
        enterCatalog()
        preservingFailure(
            block = {
                set(Prop.RESIZE_RATE, resizeRate)
                mode = Mode.UNKNOWN
                set(Prop.COMPRESSION, 1)
                mode = Mode.PREVIEW
                invalidateCursor()
                readResizedJpeg(handle)
            },
            cleanup = {
                if (!channel.desynchronized) withContext(NonCancellable) { enterCatalog() }
            },
        )
    }

    private suspend fun readResizedJpeg(handle: UInt): ByteArray {
        val result = ByteArrayOutputStream()
        val step = 1024 * 1024
        while (result.size() < MAX_PACKET_DATA) {
            val bytes = partial(handle, result.size().toLong(), step).bytes
            result.write(bytes)
            if (bytes.size < step) return MediaValidation.jpeg(result.toByteArray())
        }
        throw ProtocolFailure(FailureReason.BAD_MEDIA)
    }

    suspend fun keepAliveD212(): Map<Int, UInt> = wire.withLock {
        requireOpen()
        readEvents()
    }

    suspend fun keepAliveIfIdle(): Boolean = wire.withLock {
        requireOpen()
        if (channel.idleMs < KEEP_ALIVE_MS) return@withLock false
        readEvents()
        true
    }

    private suspend fun readEvents(): Map<Int, UInt> {
        invalidateCursor()
        return decodeEvents(get(Prop.EVENTS))
    }

    override suspend fun <T> whileReady(block: suspend () -> T): T = coroutineScope {
        val heartbeats = launch {
            while (true) {
                val wait = wire.withLock {
                    // Let the failed foreground exchange report its original link error.
                    if (channel.desynchronized) return@launch
                    KEEP_ALIVE_MS - channel.idleMs
                }
                if (wait > 0) delay(wait)
                else runHeartbeat {
                    wire.withLock {
                        if (!channel.desynchronized && channel.idleMs >= KEEP_ALIVE_MS) {
                            requireOpen()
                            readEvents()
                        }
                    }
                }
            }
        }
        try {
            block()
        } finally {
            heartbeats.cancelAndJoin()
        }
    }

    override suspend fun beforeClose() {
        if (mode == Mode.CATALOG) return
        preservingFailure(
            block = { set(Prop.COMPRESSION, 0, timeoutMs = 2_000, retryOnBusy = false) },
            cleanup = {
                if (!channel.desynchronized) set(Prop.REAL_SIZE, 0, timeoutMs = 2_000, retryOnBusy = false)
            },
        )
    }

    override suspend fun afterClose() {
        initIo { transport.writeAll(leBuffer(8).putInt(8).putInt(-1).array(), 2_000) }
    }

    private suspend fun get(prop: UInt, timeoutMs: Int = 10_000): ByteArray =
        channel.transact(Op.GET_PROP, listOf(prop), timeoutMs = timeoutMs).checked().bytes

    private suspend fun transactReady(opcode: Int, params: List<UInt>, maxWaitMs: Int): PtpReply {
        val start = clock.markNow()
        var remaining = maxWaitMs.toLong()
        while (true) {
            val reply = channel.transact(opcode, params, timeoutMs = remaining.toInt().coerceAtLeast(1))
            if (reply.code !in NOT_READY_CODES) return reply
            remaining = maxWaitMs - start.elapsedNow().inWholeMilliseconds
            if (remaining <= READY_POLL_MS) return reply
            delay(READY_POLL_MS)
            remaining = maxWaitMs - start.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) return reply
        }
    }

    private suspend fun set(prop: UInt, value: Int, timeoutMs: Int = 10_000, retryOnBusy: Boolean = true) =
        setProperty(prop, timeoutMs, retryOnBusy) { u16Bytes(value) }

    private suspend fun setProperty(
        prop: UInt,
        timeoutMs: Int = 10_000,
        retryOnBusy: Boolean = true,
        payload: suspend () -> ByteArray,
    ) {
        repeat(if (retryOnBusy) 5 else 1) { attempt ->
            val value = payload()
            if (value.size !in 1..4) throw badPacket()
            val reply = channel.transact(Op.SET_PROP, listOf(prop), value, timeoutMs)
            if (reply.code != PTP_BUSY || !retryOnBusy || attempt == 4) {
                reply.checked()
                return
            }
            delay(100)
        }
    }

    private suspend fun exchangeInit() {
        repeat(INIT_ATTEMPTS) { attempt ->
            try {
                if (attempt > 0) replaceTransport(initIo { checkNotNull(reopenTransport).invoke() })
                initIo { initializeSocket() }
                return
            } catch (failure: ProtocolFailure) {
                try {
                    releaseTransport()
                } catch (cleanup: ProtocolFailure) {
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
                if (failure.reason !in INIT_RETRY_REASONS || reopenTransport == null ||
                    attempt == INIT_ATTEMPTS - 1
                ) throw failure
                delay(500)
            }
        }
    }

    private suspend fun initializeSocket() {
        transport.writeAll(initPacket(clientName, transport.localIpv4), 5_000)
        val header = transport.readExact(8, 5_000)
        if (header.size != 8) throw badPacket()
        val length = header.u32(0)
        val type = header.u32(4)
        if (length == 68u && type == 2u) {
            val body = transport.readExact(60, 5_000)
            if (body.size != 60 || !body.copyOfRange(4, 20).contentEquals(RESPONDER_MARKER)) throw badPacket()
            return
        }
        if (length != 12u || type != 5u || transport.readExact(4, 5_000).size != 4) throw badPacket()
        throw ProtocolFailure(FailureReason.PTP_REFUSED)
    }

    private suspend inline fun <T> initIo(block: () -> T): T = try {
        block()
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: SocketTimeoutException) {
        throw ProtocolFailure(FailureReason.TCP_TIMEOUT)
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.TCP_DISCONNECTED)
    }

    companion object {
        const val PORT = 55740
        const val HOST = "192.168.0.1"
        const val KEEP_ALIVE_MS = 10_000L
        private const val APPROVAL_MS = 120_000L
        private const val INIT_ATTEMPTS = 3
        private const val READY_POLL_MS = 250L
        private val NOT_READY_CODES = setOf(PTP_BUSY, PTP_STORE_NOT_AVAILABLE, PTP_GENERAL_ERROR)
        private val INIT_RETRY_REASONS = setOf(
            FailureReason.TCP_TIMEOUT, FailureReason.TCP_DISCONNECTED, FailureReason.TCP_CONNECT_FAILED,
            FailureReason.BAD_PACKET, FailureReason.PTP_REFUSED,
        )
        private val RESPONDER_MARKER = byteArrayOf(
            0x08, 0x70, 0xB0.toByte(), 0x61, 0x0A, 0x8B.toByte(), 0x45, 0x93.toByte(),
            0xB2.toByte(), 0xE7.toByte(), 0x93.toByte(), 0x57, 0xDD.toByte(), 0x36, 0xE0.toByte(), 0x50,
        )

        private fun initPacket(name: String, ipv4: UInt): ByteArray {
            val units = name.toByteArray(Charsets.UTF_16LE)
            require(units.size <= 52 && '\u0000' !in name)
            return leBuffer(82).putInt(82).putInt(1).putInt(0x8F53E4F2u.toInt())
                .putInt(0x5D48A5AD).putInt(0x0B7FB287).putInt(0xD0DED5D3u.toInt())
                .putInt(ipv4.toInt()).put(units).array()
        }
    }
}
