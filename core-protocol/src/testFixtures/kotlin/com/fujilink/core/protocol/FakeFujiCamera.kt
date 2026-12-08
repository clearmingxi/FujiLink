package com.fujilink.core.protocol

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MAX_PACKET_DATA
import com.fujilink.core.protocol.ptp.Op
import com.fujilink.core.protocol.ptp.PTP_GENERAL_ERROR
import com.fujilink.core.protocol.ptp.PTP_INVALID_PARAMETER
import com.fujilink.core.protocol.ptp.PTP_OK
import com.fujilink.core.protocol.ptp.PTP_SESSION_ALREADY_OPEN
import com.fujilink.core.protocol.ptp.Prop
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.UsbBulkIo
import com.fujilink.core.protocol.ptp.UsbBulkPtpTransport
import com.fujilink.core.protocol.ptp.leBuffer
import com.fujilink.core.protocol.ptp.ptpContainer
import com.fujilink.core.protocol.ptp.smallUInt
import com.fujilink.core.protocol.ptp.u16
import com.fujilink.core.protocol.ptp.u16Bytes
import com.fujilink.core.protocol.ptp.u32
import java.nio.ByteBuffer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakeFujiCamera(
    private val files: Map<UInt, CameraObject> = mapOf(HANDLE to CameraObject("DSCF0001.JPG", jpeg())),
    private val mode: Mode = Mode.WIFI,
    private val faults: Set<Fault> = emptySet(),
    private val nowMs: () -> Long = { 0L },
) {
    enum class Mode { WIFI, USB }

    enum class Fault {
        INIT_TIMEOUT, INVALID_INIT_ACK, GALLERY_BUSY, CATALOG_UNAVAILABLE,
        MALFORMED_HANDLES, CATALOG_PREVIEW_SIZE, COLD_REBOOT, TCP_DROP,
        WRONG_TRANSACTION, USB_SESSION_ALREADY_OPEN, USB_ZERO_LENGTH_PACKET, USB_UNALIGNED_OFFSET,
        SHORT_PARTIAL, INVALID_RAF_RANGE, CARD_RENUMBERED, OVERSIZED_CONTAINER,
    }

    data class CameraObject(
        val name: String,
        val bytes: ByteArray,
        val format: Int = 0x3801,
        val storageId: UInt = 0xf001_0001u,
        val parent: UInt = 0x1020u,
        val captureDate: String = "20261208T120000.0+0800",
    )

    data class Command(val opcode: Int, val params: List<UInt>, val tid: UInt, val atMs: Long)
    data class PropertyWrite(val property: UInt, val value: UInt)
    data class CommandKey(val opcode: Int, val property: UInt? = null)

    val commands = mutableListOf<Command>()
    val propertyWrites = mutableListOf<PropertyWrite>()
    val observedFaults = mutableSetOf<Fault>()
    val bulkBufferSizes = mutableSetOf<Int>()
    val scriptedReplies = mutableMapOf<CommandKey, ArrayDeque<Int>>()
    var closeWriteAttempts = 0
        private set
    var goodbyes = 0
        private set
    var zlpCount = 0
        private set
    var closed = false
        private set

    var useLegacySizeLayout = false
    var countZeroWithoutHandleDataset = false
    var dropAtOffset = 512L
    var stallReplyAfter: Int? = null
    var partialReadDelayMs = 0L
    var thumbnailJpeg: ByteArray = jpeg()
    var resizedPreviewJpeg: ByteArray? = null
    var deviceInfoData = deviceInfo()
    var approved = true
    var failSetOn: PropertyWrite? = null
    /** Raw 0xD212 reply bytes for the next polls; null keeps the well-formed approved event list. */
    var eventsPayload: ByteArray? = null

    private var initialized = mode == Mode.USB
    private var detached = false
    private var opened = false
    private var tid = if (initialized) 0u else 1u
    private var activeOpcode: Int? = null
    private var pending = byteArrayOf()
    private var pendingOffset = 0
    private var selected: UInt? = null
    private var expectedOffset: Long? = null
    private var realSize = false
    private var compression = 0u
    private val readAtZero = mutableSetOf<UInt>()

    fun connect(): PtpByteTransport = when (mode) {
        Mode.WIFI -> object : PtpByteTransport {
            override val localIpv4 = 0xC0A8_0002u
            override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) = receive(bytes)
            override suspend fun readExact(length: Int, timeoutMs: Int, onReceive: (Long) -> Unit): ByteArray {
                if (activeOpcode == stallReplyAfter && stallReplyAfter != null) awaitCancellation()
                if (fault(Fault.INIT_TIMEOUT) && !initialized) throw ProtocolFailure(FailureReason.TCP_TIMEOUT)
                if (activeOpcode == Op.PARTIAL && partialReadDelayMs > 0) delay(partialReadDelayMs)
                assertTrue(pending.size - pendingOffset >= length, "truncated fake reply")
                if (length > 0) onReceive(System.nanoTime())
                return pending.copyOfRange(pendingOffset, pendingOffset + length).also { pendingOffset += length }
            }
            override fun close() { closed = true }
        }
        Mode.USB -> UsbBulkPtpTransport(object : UsbBulkIo {
            override suspend fun read(buffer: ByteArray, timeoutMs: Int): Int {
                if (activeOpcode == stallReplyAfter && stallReplyAfter != null) awaitCancellation()
                bulkBufferSizes += buffer.size
                if (activeOpcode == Op.PARTIAL && pendingOffset == 0 && zlpCount < 3 &&
                    fault(Fault.USB_ZERO_LENGTH_PACKET)
                ) {
                    zlpCount++
                    return 0
                }
                val count = minOf(buffer.size, pending.size - pendingOffset)
                assertTrue(count > 0, "no pending bulk data")
                pending.copyInto(buffer, 0, pendingOffset, pendingOffset + count)
                pendingOffset += count
                return count
            }

            override suspend fun write(bytes: ByteArray, offset: Int, timeoutMs: Int): Int {
                assertEquals(0, offset)
                receive(bytes)
                return bytes.size
            }

            override fun close() { closed = true }
        })
    }

    private fun receive(packet: ByteArray) {
        val close = packet.size >= 12 && packet.u16(4) == 1 && packet.u16(6) == Op.CLOSE
        if (close) closeWriteAttempts++
        if (closed || detached) throw ProtocolFailure(FailureReason.TCP_DISCONNECTED)
        if (!initialized) {
            receiveInit(packet)
            return
        }
        if (packet.size == 8 && packet.u32(4) == UInt.MAX_VALUE) {
            assertTrue(!opened, "goodbye before CloseSession")
            goodbyes++
            return
        }

        assertTrue(close || pendingOffset == pending.size, "PTP exchanges overlapped")
        assertEquals(1, packet.u16(4))
        assertEquals(tid, packet.u32(8), "unexpected transaction ID")
        val opcode = packet.u16(6)
        val commandBytes = packet.u32(0).toInt()
        val params = List((commandBytes - 12) / 4) { packet.u32(12 + it * 4) }
        commands += Command(opcode, params, tid, nowMs())
        activeOpcode = opcode
        assertTrue(opened || opcode == Op.OPEN || opcode == Op.CLOSE, "command outside PTP session")

        if (opcode == Op.PARTIAL && fault(Fault.OVERSIZED_CONTAINER)) {
            respond(leBuffer(12).putInt(MAX_PACKET_DATA + 13).putShort(2).putShort(opcode.toShort())
                .putInt((tid++).toInt()).array())
            return
        }

        val scripted = if (Fault.GALLERY_BUSY in faults) {
            val property = if (opcode == Op.GET_PROP || opcode == Op.SET_PROP) params.single() else null
            scriptedReplies[CommandKey(opcode, property)]?.removeFirstOrNull()
        } else null
        if (scripted != null && scripted != PTP_OK) {
            observedFaults += Fault.GALLERY_BUSY
            reply(opcode, scripted)
            return
        }

        when (opcode) {
            Op.OPEN -> {
                assertEquals(listOf(1u), params)
                if (fault(Fault.USB_SESSION_ALREADY_OPEN)) reply(opcode, PTP_SESSION_ALREADY_OPEN)
                else {
                    opened = true
                    reply(opcode)
                }
            }
            Op.CLOSE -> {
                opened = false
                reply(opcode)
            }
            Op.STORAGE_IDS -> reply(opcode, data = wordArray(listOf(0xf001_0001u)))
            Op.DEVICE_INFO -> reply(opcode, data = deviceInfoData)
            Op.HANDLES -> {
                assertEquals(Mode.USB, mode, "Wi-Fi catalog must avoid GetObjectHandles")
                reply(opcode, data = handles())
            }
            Op.GET_PROP -> getProperty(opcode, params.single())
            Op.SET_PROP -> setProperty(opcode, params.single(), packet, commandBytes)
            Op.INFO -> {
                selected = params.single()
                expectedOffset = null
                reply(opcode, data = objectInfo(currentFile(params.single())))
            }
            Op.THUMB -> {
                if (mode == Mode.WIFI) {
                    assertEquals(params.single(), selected)
                    assertEquals(null, expectedOffset)
                    assertTrue(!realSize)
                }
                selected = null
                reply(opcode, data = thumbnailJpeg + ByteArray(100))
            }
            Op.PARTIAL -> readPartial(opcode, params)
            else -> reply(opcode)
        }
    }

    private fun receiveInit(packet: ByteArray) {
        assertEquals(82, packet.size)
        assertEquals(82u, packet.u32(0))
        assertEquals(1u, packet.u32(4))
        assertEquals(0x8F53E4F2u, packet.u32(8))
        assertEquals(0xC0A8_0002u, packet.u32(24))
        assertEquals("FujiLink", String(packet, 28, packet.size - 28, Charsets.UTF_16LE).trimEnd('\u0000'))
        if (Fault.INIT_TIMEOUT in faults) return
        val marker = if (fault(Fault.INVALID_INIT_ACK)) ByteArray(16) else byteArrayOf(
            8, 112, -80, 97, 10, -117, 69, -109, -78, -25, -109, 87, -35, 54, -32, 80,
        )
        respond(leBuffer(68).putInt(68).putInt(2).putInt(1).put(marker).array())
        initialized = true
    }

    private fun getProperty(opcode: Int, property: UInt) {
        if (property in setOf(Prop.OBJECT_COUNT, Prop.OBJECT_HANDLES) && fault(Fault.CATALOG_UNAVAILABLE)) {
            reply(opcode, PTP_GENERAL_ERROR)
            return
        }
        val data = when (property) {
            Prop.EVENTS -> {
                selected = null
                eventsPayload ?: leBuffer(8).putShort(1).putShort(0xDF00.toShort()).putInt(if (approved) 6 else 0).array()
            }
            Prop.VIEW_VERSION -> u16Bytes(3)
            Prop.OBJECT_COUNT -> u16Bytes(files.size)
            Prop.OBJECT_HANDLES -> if (countZeroWithoutHandleDataset && files.isEmpty()) null else handles()
            else -> u16Bytes(0)
        }
        reply(opcode, data = data)
    }

    private fun setProperty(opcode: Int, property: UInt, packet: ByteArray, commandBytes: Int) {
        assertEquals(2, packet.u16(commandBytes + 4))
        assertEquals(opcode, packet.u16(commandBytes + 6))
        assertEquals(tid, packet.u32(commandBytes + 8))
        assertEquals(packet.size - commandBytes, packet.u32(commandBytes).toInt())
        val value = packet.copyOfRange(commandBytes + 12, packet.size).smallUInt()
        val write = PropertyWrite(property, value)
        propertyWrites += write
        if (write == failSetOn) {
            reply(opcode, PTP_GENERAL_ERROR)
            return
        }
        when (property) {
            Prop.REAL_SIZE -> realSize = value == 1u
            Prop.COMPRESSION -> compression = value
        }
        selected = null
        expectedOffset = null
        reply(opcode)
    }

    private fun readPartial(opcode: Int, params: List<UInt>) {
        val handle = params[0]
        val offset = params[1].toLong()
        val length = params[2].toInt()
        if (offset == dropAtOffset && fault(Fault.TCP_DROP)) {
            detached = true
            throw ProtocolFailure(FailureReason.TCP_DISCONNECTED)
        }
        if (offset % 512 != 0L && fault(Fault.USB_UNALIGNED_OFFSET)) {
            reply(opcode, PTP_INVALID_PARAMETER)
            return
        }
        if (mode == Mode.WIFI) {
            assertEquals(handle, selected, "missing GetObjectInfo cursor reset")
            assertTrue(expectedOffset == null || expectedOffset == offset, "nonsequential Wi-Fi read")
            assertTrue((realSize && compression == 2u) || (!realSize && compression == 1u))
        }
        if (offset > 0 && handle !in readAtZero && fault(Fault.COLD_REBOOT)) {
            selected = null
            expectedOffset = null
            reply(opcode, PTP_INVALID_PARAMETER)
            return
        }
        if (offset == 0L) readAtZero += handle
        val file = currentFile(handle)
        val media = if (compression == 1u) resizedPreviewJpeg ?: defaultResizedPreview else file.bytes
        val end = minOf(offset + length, media.size.toLong()).toInt()
        expectedOffset = end.toLong()
        var body = if (offset < end) media.copyOfRange(offset.toInt(), end) else byteArrayOf()
        if (body.isNotEmpty() && fault(Fault.SHORT_PARTIAL)) body = body.copyOf(body.size - 1)
        reply(opcode, data = body, wrongTid = fault(Fault.WRONG_TRANSACTION))
    }

    private fun reply(opcode: Int, code: Int = PTP_OK, data: ByteArray? = null, wrongTid: Boolean = false) {
        val replyTid = if (wrongTid) tid + 1u else tid
        val packet = if (data == null) byteArrayOf() else ptpContainer(2, opcode, replyTid, data)
        respond(packet + ptpContainer(3, code, tid++))
    }

    private fun respond(bytes: ByteArray) {
        pending = bytes
        pendingOffset = 0
    }

    private fun handles(): ByteArray = wordArray(files.keys.toList()).also {
        if (fault(Fault.MALFORMED_HANDLES)) leBuffer(4).putInt(files.size + 1).array().copyInto(it)
    }

    private fun currentFile(handle: UInt): CameraObject {
        val file = files.getValue(handle)
        return when {
            fault(Fault.CARD_RENUMBERED) -> file.copy(
                storageId = file.storageId + 1u,
                captureDate = "20261208T130000",
                bytes = file.bytes.copyOf().also { it[it.lastIndex - 2] = 0x2a },
            )
            fault(Fault.INVALID_RAF_RANGE) -> file.copy(
                bytes = file.bytes.copyOf().also { ByteBuffer.wrap(it).putInt(88, -1) },
            )
            else -> file
        }
    }

    private fun objectInfo(file: CameraObject): ByteArray {
        val reportedSize = if (!realSize && fault(Fault.CATALOG_PREVIEW_SIZE)) 167_936 else file.bytes.size
        val strings = ptpString(file.name) + ptpString(file.captureDate) + byteArrayOf(0, 0)
        return leBuffer(52 + strings.size).apply {
            putInt(0, file.storageId.toInt())
            putShort(4, file.format.toShort())
            putInt(38, file.parent.toInt())
            if (useLegacySizeLayout) {
                putInt(8, 0x0010_0000)
                putInt(13, reportedSize)
            } else putInt(8, reportedSize)
            position(52)
            put(strings)
        }.array()
    }

    private fun fault(fault: Fault): Boolean = (fault in faults).also { if (it) observedFaults += fault }

    companion object {
        const val HANDLE = 0xF000_0001u
        private val defaultResizedPreview by lazy { jpeg(2 * 1024 * 1024 + 999) }

        fun jpeg(scanBytes: Int = 32): ByteArray =
            byteArrayOf(-1, -40, -1, -31, 0, 4, -1, -39, -1, -38, 0, 2) +
                ByteArray(scanBytes) { (it % 251).toByte() } + byteArrayOf(-1, -39)

        fun raf(preview: ByteArray): ByteArray {
            val bytes = ByteArray(148 + preview.size + 800)
            "FUJIFILMCCD-RAW ".toByteArray().copyInto(bytes)
            ByteBuffer.wrap(bytes).putInt(84, 148).putInt(88, preview.size)
            preview.copyInto(bytes, 148)
            return bytes
        }

        fun deviceInfo(model: String = "X-T30 III", firmware: String = "1.10"): ByteArray =
            leBuffer(8).putShort(100).putInt(0x000e).putShort(100).array() +
                ptpString("FUJIFILM") + u16Bytes(0) +
                shortArray(listOf(Op.DEVICE_INFO, Op.OPEN, Op.CLOSE, Op.PARTIAL)) +
                shortArray(listOf(0x4002)) + shortArray(listOf(0x5001)) +
                shortArray(emptyList()) + shortArray(listOf(0x3801, 0xb103)) +
                ptpString("FUJIFILM") + ptpString(model) + ptpString(firmware) + ptpString("fixture-id")

        private fun ptpString(text: String): ByteArray =
            if (text.isEmpty()) byteArrayOf(0)
            else byteArrayOf((text.length + 1).toByte()) + (text + '\u0000').toByteArray(Charsets.UTF_16LE)

        private fun shortArray(values: List<Int>): ByteArray = leBuffer(4 + 2 * values.size).apply {
            putInt(values.size)
            values.forEach { putShort(it.toShort()) }
        }.array()

        private fun wordArray(values: List<UInt>): ByteArray = leBuffer(4 + 4 * values.size).apply {
            putInt(values.size)
            values.forEach { putInt(it.toInt()) }
        }.array()
    }
}
