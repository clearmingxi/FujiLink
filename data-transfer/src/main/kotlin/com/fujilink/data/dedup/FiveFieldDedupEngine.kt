package com.fujilink.data.dedup

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.data.db.TransferJob

data class MediaIdentity(
    val cameraKey: String,
    val storageId: Long,
    val fileName: String,
    val fileSize: Long,
    val captureTimeOrPrefixHash: String,
)

class FiveFieldDedupEngine {
    /** The input must be original metadata. A catalog preview size must never reach this method. */
    suspend fun identify(
        cameraKey: String,
        original: PtpObjectInfo,
        readPrefix: suspend (length: Int) -> ByteArray,
    ): MediaIdentity {
        if (original.size !in 1..UInt.MAX_VALUE.toLong()) throw ProtocolFailure(FailureReason.BAD_PACKET)
        val discriminator = if (original.captureDate.isNotBlank()) {
            "time:${original.captureDate}"
        } else {
            val length = minOf(PREFIX_BYTES.toLong(), original.size).toInt()
            val prefix = readPrefix(length)
            if (prefix.size != length) throw ProtocolFailure(FailureReason.SHORT_READ)
            "sha256:${prefix.inputStream().use { MediaValidation.sha256(it) }}"
        }
        return MediaIdentity(cameraKey, original.storageId.toLong(), original.filename, original.size, discriminator)
    }

    suspend fun fingerprint(identity: MediaIdentity): String {
        val fields = listOf(
            identity.cameraKey, identity.storageId.toString(), identity.fileName,
            identity.fileSize.toString(), identity.captureTimeOrPrefixHash,
        )
        // Length-prefix each UTF-8 field so delimiters in camera filenames cannot alias another tuple.
        val framed = fields.joinToString("") { "${it.toByteArray(Charsets.UTF_8).size}:$it" }
        return framed.byteInputStream().use { MediaValidation.sha256(it) }
    }

    internal fun candidate(job: TransferJob, obj: PtpObjectInfo, realSize: Boolean): Boolean =
        !obj.isFolder && obj.kind != null && obj.storageId.toLong() == job.storageId &&
            obj.filename == job.fileName && obj.captureDate == job.captureTime &&
            (!realSize || obj.size == job.expectedSize)

    internal suspend fun remap(
        job: TransferJob,
        originals: Collection<PtpObjectInfo>,
        readPrefix: suspend (UInt, Int) -> ByteArray,
    ): PtpObjectInfo? {
        val candidates = originals.filter { candidate(job, it, realSize = true) }
        val matching = if (job.captureTime.isNotBlank()) candidates else candidates.filter {
            identify(job.cameraKey, it) { n -> readPrefix(it.handle, n) }
                .captureTimeOrPrefixHash == job.captureTimeOrPrefixHash
        }
        // An ambiguous directory match is unsafe for either resuming a part or skipping an import.
        return matching.singleOrNull()
    }

    companion object {
        const val PREFIX_BYTES = 4 * 1024
    }
}
