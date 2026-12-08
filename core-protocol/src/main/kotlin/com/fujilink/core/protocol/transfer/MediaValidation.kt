package com.fujilink.core.protocol.transfer

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MAX_PACKET_DATA
import com.fujilink.core.protocol.ptp.MediaKind

import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object MediaValidation {
    private val rafMagic = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)

    internal fun validFileHeader(header: ByteArray, kind: MediaKind): Boolean = when (kind) {
        MediaKind.JPG -> header.size >= 3 && header.u8(0) == 0xff && header.u8(1) == 0xd8 && header.u8(2) == 0xff
        MediaKind.RAF -> header.size >= rafMagic.size && header.copyOf(rafMagic.size).contentEquals(rafMagic)
        MediaKind.MOV -> header.size >= 8 && String(header, 4, 4, Charsets.US_ASCII) in setOf("ftyp", "wide", "moov", "mdat")
    }

    internal fun rafJpegRange(header: ByteArray, fileLength: Long): IntRange {
        if (header.size < 92 || !validFileHeader(header, MediaKind.RAF)) throw ProtocolFailure(FailureReason.BAD_MEDIA)
        val offset = header.u32be(84)
        val length = header.u32be(88)
        val end = offset + length
        if (offset < 92 || length < 4 || end > fileLength || end > MAX_PACKET_DATA) {
            throw ProtocolFailure(FailureReason.BAD_MEDIA)
        }
        return offset.toInt() until end.toInt()
    }

    /** Find the marker in the JPEG stream, allowing padding after EOI but ignoring FF D9 within segments. */
    internal fun jpeg(bytes: ByteArray): ByteArray {
        if (!validFileHeader(bytes, MediaKind.JPG)) throw ProtocolFailure(FailureReason.BAD_MEDIA)
        var at = 2
        var inScan = false
        var sawScan = false
        while (at < bytes.size) {
            if (inScan) {
                while (at < bytes.size && bytes.u8(at) != 0xff) at++
            } else if (bytes.u8(at) != 0xff) break
            while (at < bytes.size && bytes.u8(at) == 0xff) at++
            if (at == bytes.size) break
            val marker = bytes.u8(at++)
            if (inScan && (marker == 0 || marker in 0xd0..0xd7)) continue
            if (marker == 0xd9 && sawScan) return if (at == bytes.size) bytes else bytes.copyOf(at)
            if (marker == 0x01) continue
            if (marker == 0 || marker in 0xd0..0xd9 || at + 2 > bytes.size) break
            val length = bytes.u8(at) * 256 + bytes.u8(at + 1)
            if (length < 2 || at + length > bytes.size) break
            inScan = marker == 0xda
            sawScan = sawScan || inScan
            at += length
        }
        throw ProtocolFailure(FailureReason.BAD_MEDIA)
    }

    suspend fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { ((it.toInt() and 0xff) + 256).toString(16).substring(1) }
    }

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
    private fun ByteArray.u32be(at: Int): Long =
        (0 until 4).fold(0L) { acc, i -> (acc shl 8) or u8(at + i).toLong() }
}
