package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.profile.WifiObjectSizeLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.util.Locale

internal object Op {
    const val DEVICE_INFO = 0x1001
    const val OPEN = 0x1002
    const val CLOSE = 0x1003
    const val STORAGE_IDS = 0x1004
    const val HANDLES = 0x1007
    const val INFO = 0x1008
    const val THUMB = 0x100A
    const val PROP_DESC = 0x1014
    const val GET_PROP = 0x1015
    const val SET_PROP = 0x1016
    const val PARTIAL = 0x101B
}

internal object Prop {
    const val EVENTS = 0xD212u
    const val CAMERA_STATE = 0xDF00
    const val CLIENT_STATE = 0xDF01u
    const val VIEW_VERSION = 0xDF28u
    const val COMPRESSION = 0xD226u
    const val REAL_SIZE = 0xD227u
    const val RESIZE_RATE = 0xD22Eu
    const val OBJECT_COUNT = 0xD620u
    const val OBJECT_HANDLES = 0xD621u
}

internal const val PTP_OK = 0x2001
internal const val PTP_GENERAL_ERROR = 0x2002
internal const val PTP_STORE_NOT_AVAILABLE = 0x2013
internal const val PTP_BUSY = 0x2019
internal const val PTP_INVALID_PARAMETER = 0x201D
internal const val PTP_SESSION_ALREADY_OPEN = 0x201E
internal const val MAX_PACKET_DATA = 8 * 1024 * 1024

enum class MediaKind(val mime: String) {
    JPG("image/jpeg"), RAF("image/x-fuji-raf"), MOV("video/quicktime");

    companion object {
        fun of(filename: String): MediaKind? = when (filename.substringAfterLast('.', "").uppercase(Locale.ROOT)) {
            "JPG", "JPEG" -> JPG
            "RAF" -> RAF
            "MOV" -> MOV
            else -> null
        }
    }
}

data class PtpObjectInfo(
    val handle: UInt,
    val filename: String,
    val size: Long,
    val format: Int,
    val storageId: UInt = 0u,
    val captureDate: String = "",
    val parentObject: UInt = 0u,
) {
    val kind: MediaKind? get() = MediaKind.of(filename)
    val isFolder: Boolean get() = format == 0x3001

    companion object {
        internal fun decode(
            handle: UInt,
            bytes: ByteArray,
            wifi: Boolean,
            profile: CameraCapabilityProfile,
        ): PtpObjectInfo {
            val strings = PtpDataReader(bytes, offset = 52)
            val name = strings.readString()
            if (name.isBlank() || name.any { it.isISOControl() || it == '/' || it == '\\' } ||
                name == "." || name == ".."
            ) throw badPacket()

            // The trailing strings may be omitted by some cameras. Keep the camera's date representation.
            val captureDate = if (strings.hasRemaining) strings.readString() else ""
            if (strings.hasRemaining) strings.readString() // Modification date
            if (strings.hasRemaining) strings.readString() // Keywords

            val standardSize = bytes.u32(8)
            val legacy = wifi && profile.wifiObjectSizeLayout == WifiObjectSizeLayout.LEGACY_SENTINEL &&
                (standardSize == 0u || (standardSize == 0x0010_0000u && bytes[12] == 0.toByte()))
            return PtpObjectInfo(
                handle = handle,
                filename = name,
                size = (if (legacy) bytes.u32(13) else standardSize).toLong(),
                format = bytes.u16(4),
                storageId = bytes.u32(0),
                captureDate = captureDate,
                parentObject = bytes.u32(38),
            )
        }
    }
}

data class PtpDeviceInfo(
    val standardVersion: Int,
    val vendorExtensionId: UInt,
    val vendorExtensionVersion: Int,
    val vendorExtensionDescription: String,
    val functionalMode: Int,
    val supportedOperations: List<Int>,
    val supportedEvents: List<Int>,
    val supportedProperties: List<Int>,
    val captureFormats: List<Int>,
    val imageFormats: List<Int>,
    val manufacturer: String,
    val model: String,
    val firmwareVersion: String,
) {
    companion object {
        internal fun decode(bytes: ByteArray): PtpDeviceInfo {
            val reader = PtpDataReader(bytes)
            val info = PtpDeviceInfo(
                standardVersion = reader.readU16(),
                vendorExtensionId = reader.readU32(),
                vendorExtensionVersion = reader.readU16(),
                vendorExtensionDescription = reader.readString(),
                functionalMode = reader.readU16(),
                supportedOperations = reader.readU16Array(),
                supportedEvents = reader.readU16Array(),
                supportedProperties = reader.readU16Array(),
                captureFormats = reader.readU16Array(),
                imageFormats = reader.readU16Array(),
                manufacturer = reader.readString(),
                model = reader.readString(),
                firmwareVersion = reader.readString(),
            )
            // Validate the optional tail without retaining a device serial number.
            if (reader.hasRemaining) reader.readString()
            return info
        }
    }
}

/** Bounded reader for PTP datasets with length-prefixed UTF-16LE strings. */
private class PtpDataReader(private val bytes: ByteArray, private var offset: Int = 0) {
    val hasRemaining: Boolean get() = offset < bytes.size

    fun readU16(): Int = bytes.u16(take(2))
    fun readU32(): UInt = bytes.u32(take(4))

    fun readU16Array(): List<Int> {
        val count = readU32().toLong()
        if (count > (bytes.size - offset) / 2) throw badPacket()
        return List(count.toInt()) { readU16() }
    }

    fun readString(): String {
        val units = bytes[take(1)].toInt() and 0xff
        if (units == 0) return ""
        val contentBytes = (units - 1) * 2
        val start = take(units * 2)
        if (bytes.u16(start + contentBytes) != 0) throw badPacket()
        val text = try {
            Charsets.UTF_16LE.newDecoder().decode(ByteBuffer.wrap(bytes, start, contentBytes)).toString()
        } catch (_: CharacterCodingException) {
            throw badPacket()
        }
        if ('\u0000' in text) throw badPacket()
        return text
    }

    private fun take(length: Int): Int {
        if (length > bytes.size - offset) throw badPacket()
        val start = offset
        offset += length
        return start
    }
}

data class PtpTiming(
    val durationMs: Double,
    val ttfbMs: Double?,
    val xferMs: Double?,
    val receives: Int,
    val maxGapMs: Double,
)

data class PtpChunk(val bytes: ByteArray, val timing: PtpTiming)

internal data class PtpReply(val code: Int, val bytes: ByteArray, val timing: PtpTiming) {
    fun checked(): PtpReply {
        if (code != PTP_OK) {
            val reason = if (code == 0x2003 || code == 0x2004) FailureReason.SESSION_LOST else FailureReason.PTP_REFUSED
            throw ProtocolFailure(reason, ptpCode = code)
        }
        return this
    }
}

internal fun badPacket(): ProtocolFailure = ProtocolFailure(FailureReason.BAD_PACKET)

internal fun ByteArray.u16(at: Int): Int =
    (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)

internal fun ByteArray.u32(at: Int): UInt =
    u16(at).toUInt() or (u16(at + 2).toUInt() shl 16)

internal fun ByteArray.smallUInt(): UInt {
    if (size !in 1..4) throw badPacket()
    return foldRight(0u) { byte, value -> (value shl 8) or (byte.toUInt() and 0xffu) }
}

internal fun u16Bytes(value: Int): ByteArray = byteArrayOf(value.toByte(), (value ushr 8).toByte())

internal fun leBuffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

internal fun decodeHandles(bytes: ByteArray): List<UInt> {
    if (bytes.size < 4) throw badPacket()
    val count = bytes.u32(0).toLong()
    if (count > 100_000 || bytes.size.toLong() != 4 + count * 4) throw badPacket()
    return List(count.toInt()) { bytes.u32(4 + it * 4) }.also { handles ->
        if (handles.size != handles.toSet().size || 0u in handles) throw badPacket()
    }
}

/**
 * Decodes the 0xD212 event list as count:u16 followed by (code:u16, value:u32) entries.
 *
 * The event list is a status poll, not a transfer payload. X-T30 III fw 1.10 occasionally answers with a
 * short tail entry (for example `01 00 2F D2 01 00 00` when the database-filename event 0xD22F changes),
 * and a strict length check would tear down a healthy link. Entries that do not fit completely are ignored.
 */
internal fun decodeEvents(bytes: ByteArray): Map<Int, UInt> {
    if (bytes.size < 2) return emptyMap()
    val count = minOf(bytes.u16(0), (bytes.size - 2) / 6)
    return (0 until count).associate { i ->
        val at = 2 + i * 6
        bytes.u16(at) to bytes.u32(at + 2)
    }
}

internal fun elapsedMs(from: Long, to: Long = System.nanoTime()): Double = (to - from) / 1_000_000.0
