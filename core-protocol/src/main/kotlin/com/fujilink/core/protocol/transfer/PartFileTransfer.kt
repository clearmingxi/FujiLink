package com.fujilink.core.protocol.transfer

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MAX_PACKET_DATA
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpChunk
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import kotlin.time.TimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class VerifiedPart(val file: File, val length: Long, val resumeOffset: Long, val sha256: String)

data class TransferProgress(val bytesCommitted: Long, val totalBytes: Long, val bytesPerSecond: Double)

class PartFileTransfer internal constructor(
    private val availableSpace: (File) -> Long = { it.usableSpace },
    private val commitBlock: (RandomAccessFile, ByteArray) -> Unit,
) {
    constructor() : this(commitBlock = { file, bytes ->
        file.write(bytes)
        file.fd.sync()
    })

    /**
     * Receives one object into its private, identity-bound part file. A reference hash is optional.
     * The returned digest is always computed from the complete local file.
     */
    suspend fun receive(
        partFile: File,
        kind: MediaKind,
        expectedLength: Long,
        chunkSize: Int,
        expectedSha256: String? = null,
        onProgress: suspend (TransferProgress) -> Unit = {},
        read: suspend (offset: Long, length: Int) -> PtpChunk,
    ): VerifiedPart = withContext(Dispatchers.IO) {
        require(expectedLength in 1..UInt.MAX_VALUE.toLong())
        require(chunkSize in BLOCK_ALIGNMENT..MAX_PACKET_DATA && chunkSize % BLOCK_ALIGNMENT == 0)
        require(expectedSha256 == null || expectedSha256.matches(LOWER_SHA256))
        storageIo {
            RandomAccessFile(partFile, "rw").use { file ->
                val lock = try {
                    file.channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } ?: throw ProtocolFailure(FailureReason.STORAGE_IO)
                lock.use {
                    receiveLocked(file, partFile, kind, expectedLength, chunkSize, expectedSha256, onProgress, read)
                }
            }
        }
    }

    private suspend fun receiveLocked(
        file: RandomAccessFile,
        partFile: File,
        kind: MediaKind,
        expectedLength: Long,
        chunkSize: Int,
        expectedSha256: String?,
        onProgress: suspend (TransferProgress) -> Unit,
        read: suspend (Long, Int) -> PtpChunk,
    ): VerifiedPart {
        val previous = file.length()
        if (previous == expectedLength && validHeader(file, kind)) {
            val digest = partFile.inputStream().use { MediaValidation.sha256(it) }
            if (expectedSha256 == null || digest == expectedSha256) {
                onProgress(TransferProgress(expectedLength, expectedLength, 0.0))
                return VerifiedPart(partFile, expectedLength, expectedLength, digest)
            }
        }

        val resume = if (previous < expectedLength) previous / BLOCK_ALIGNMENT * BLOCK_ALIGNMENT else 0L
        val targetDirectory = partFile.absoluteFile.parentFile ?: partFile.absoluteFile
        requireAvailable(expectedLength - resume, availableSpace(targetDirectory))
        truncate(file, resume)
        file.seek(resume)
        onProgress(TransferProgress(resume, expectedLength, 0.0))
        val started = TimeSource.Monotonic.markNow()

        var offset = resume
        while (offset < expectedLength) {
            currentCoroutineContext().ensureActive()
            val wanted = minOf(chunkSize.toLong(), expectedLength - offset).toInt()
            val chunk = try {
                read(offset, wanted)
            } catch (failure: ProtocolFailure) {
                throw failure
            } catch (_: IOException) {
                throw ProtocolFailure(FailureReason.SESSION_LOST)
            }
            if (chunk.bytes.size != wanted) throw ProtocolFailure(FailureReason.SHORT_READ)
            currentCoroutineContext().ensureActive()

            val before = file.length()
            try {
                storageIo { commitBlock(file, chunk.bytes) }
                currentCoroutineContext().ensureActive()
                if (file.length() != before + wanted) throw ProtocolFailure(FailureReason.LENGTH_MISMATCH)
            } catch (error: Throwable) {
                try {
                    storageIo { truncate(file, before) }
                } catch (rollback: Throwable) {
                    if (rollback !== error) error.addSuppressed(rollback)
                }
                throw error
            }

            offset += wanted
            val elapsedNanos = started.elapsedNow().inWholeNanoseconds.coerceAtLeast(1)
            onProgress(TransferProgress(offset, expectedLength, (offset - resume) * 1e9 / elapsedNanos))
        }

        try {
            if (file.length() != expectedLength) throw ProtocolFailure(FailureReason.LENGTH_MISMATCH)
            if (!validHeader(file, kind)) throw ProtocolFailure(FailureReason.BAD_MEDIA)
            val digest = partFile.inputStream().use { MediaValidation.sha256(it) }
            if (expectedSha256 != null && digest != expectedSha256) {
                throw ProtocolFailure(FailureReason.SHA256_MISMATCH)
            }
            return VerifiedPart(partFile, expectedLength, resume, digest)
        } catch (failure: ProtocolFailure) {
            // Only a failed content check invalidates the committed prefix.
            try {
                storageIo { truncate(file, 0) }
            } catch (rollback: ProtocolFailure) {
                if (rollback !== failure) failure.addSuppressed(rollback)
            }
            throw failure
        }
    }

    private fun validHeader(file: RandomAccessFile, kind: MediaKind): Boolean {
        file.seek(0)
        val header = ByteArray(minOf(32L, file.length()).toInt())
        file.readFully(header)
        return MediaValidation.validFileHeader(header, kind)
    }

    private fun truncate(file: RandomAccessFile, length: Long) {
        if (file.length() == length) return
        file.channel.truncate(length)
        file.fd.sync()
    }

    private inline fun <T> storageIo(block: () -> T): T = try {
        block()
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.STORAGE_IO)
    }

    companion object {
        const val BLOCK_ALIGNMENT = 512
        const val PUBLISH_RESERVE_BYTES = 100_000_000L
        private val LOWER_SHA256 = Regex("[0-9a-f]{64}")

        fun requirePublicationSpace(fileSize: Long, availableBytes: Long) {
            require(fileSize in 1..UInt.MAX_VALUE.toLong())
            requireAvailable(fileSize + PUBLISH_RESERVE_BYTES, availableBytes)
        }

        private fun requireAvailable(requiredBytes: Long, availableBytes: Long) {
            if (availableBytes < requiredBytes) {
                throw ProtocolFailure(
                    FailureReason.STORAGE_LOW,
                    requiredBytes = requiredBytes,
                    availableBytes = availableBytes,
                )
            }
        }
    }
}
