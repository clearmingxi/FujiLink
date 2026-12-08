package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.core.protocol.transfer.PartFileTransfer
import com.fujilink.core.protocol.transfer.RafPreviewExtractor
import kotlin.time.TimeSource
import kotlinx.coroutines.sync.withLock

class FujiUsbSession(
    transport: PtpByteTransport,
    profile: CameraCapabilityProfile = CameraCapabilityProfile(),
) : FujiCardSession(transport, profile, wifi = false, clock = TimeSource.Monotonic) {
    override suspend fun setup() = openOnWire()

    override suspend fun enumerate(): List<UInt> =
        decodeHandles(channel.transact(Op.HANDLES, listOf(UInt.MAX_VALUE, 0u, 0u)).checked().bytes).sorted()

    override suspend fun preparePartial(handle: UInt, offset: Long, length: Int) {
        if (offset % PartFileTransfer.BLOCK_ALIGNMENT != 0L) {
            throw ProtocolFailure(FailureReason.USB_UNALIGNED_OFFSET)
        }
        require(length <= CameraCapabilityProfile.USB_CHUNK_BYTES)
    }

    suspend fun getDeviceInfo(): PtpDeviceInfo = wire.withLock {
        requireOpen()
        PtpDeviceInfo.decode(channel.transact(Op.DEVICE_INFO).checked().bytes)
    }

    suspend fun rafPreview(obj: PtpObjectInfo): ByteArray = wire.withLock {
        requireOpen()
        if (!profile.usbRafPreview) throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)
        require(obj.kind == MediaKind.RAF)
        RafPreviewExtractor.extract(obj.size) { offset, length -> partial(obj.handle, offset, length).bytes }
    }

    /** Read the original JPEG from offset zero. The final request may end at an unaligned EOF. */
    suspend fun jpegPreview(obj: PtpObjectInfo): ByteArray {
        require(obj.kind == MediaKind.JPG)
        if (obj.size < 4) throw ProtocolFailure(FailureReason.BAD_MEDIA)
        if (obj.size > MAX_JPEG_PREVIEW_BYTES) throw ProtocolFailure(FailureReason.PREVIEW_TOO_LARGE)

        val jpeg = ByteArray(obj.size.toInt())
        var offset = 0
        while (offset < jpeg.size) {
            val length = minOf(CameraCapabilityProfile.USB_CHUNK_BYTES, jpeg.size - offset)
            val block = readPartial(obj.handle, offset.toLong(), length).bytes
            if (block.size != length) throw ProtocolFailure(FailureReason.SHORT_READ)
            block.copyInto(jpeg, offset)
            offset += length
        }
        return MediaValidation.jpeg(jpeg)
    }

    companion object {
        const val MAX_JPEG_PREVIEW_BYTES = 32 * 1024 * 1024
    }
}
