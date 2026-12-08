package com.fujilink.core.protocol.transfer

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile

internal object RafPreviewExtractor {
    suspend fun extract(fileLength: Long, read: suspend (offset: Long, length: Int) -> ByteArray): ByteArray {
        val alignment = PartFileTransfer.BLOCK_ALIGNMENT
        if (fileLength < alignment) throw ProtocolFailure(FailureReason.BAD_MEDIA)
        val header = read(0, alignment)
        if (header.size != alignment) throw ProtocolFailure(FailureReason.SHORT_READ)
        val jpeg = MediaValidation.rafJpegRange(header, fileLength)
        val jpegEnd = jpeg.last + 1
        if (jpegEnd <= alignment) return MediaValidation.jpeg(header.copyOfRange(jpeg.first, jpegEnd))

        val alignedEnd = ((jpegEnd + alignment - 1) / alignment) * alignment
        val prefix = ByteArray(minOf(alignedEnd.toLong(), fileLength).toInt())
        header.copyInto(prefix)
        var offset = alignment
        while (offset < prefix.size) {
            val wanted = minOf(CameraCapabilityProfile.USB_CHUNK_BYTES, prefix.size - offset)
            val block = read(offset.toLong(), wanted)
            if (block.size != wanted) throw ProtocolFailure(FailureReason.SHORT_READ)
            block.copyInto(prefix, offset)
            offset += wanted
        }
        return MediaValidation.jpeg(prefix.copyOfRange(jpeg.first, jpegEnd))
    }
}
