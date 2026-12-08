package com.fujilink.data.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.fujilink.core.protocol.ptp.FujiUsbSession
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.transfer.MediaValidation
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ThumbnailCacheManager(
    context: Context,
    private val diskLimitBytes: Long = 256L * 1024 * 1024,
) {
    private val directory = File(context.cacheDir, "fujilink-thumbnails")
    private val disk = Mutex()
    private var inspectedDisk = false
    private val memory = object : LruCache<String, Bitmap>(MEMORY_LIMIT_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }

    init {
        require(diskLimitBytes >= 0)
    }

    /**
     * Use a persistent content identity, or include the session ID with a session-local handle.
     * Include the preview level when caching multiple resolutions of an object.
     */
    suspend fun getOrLoad(key: String, load: suspend () -> ByteArray): Bitmap {
        val hash = key.byteInputStream().use { MediaValidation.sha256(it) }
        memory.get(hash)?.let { return it }
        val file = File(directory, "$hash.jpg")
        val cached = withContext(Dispatchers.IO) {
            disk.withLock {
                if (!inspectedDisk) {
                    directory.listFiles { item -> item.name.startsWith("thumbnail-") && item.extension == "tmp" }
                        ?.forEach { it.delete() }
                    trimDisk()
                    inspectedDisk = true
                }
                if (file.length() in 1..minOf(diskLimitBytes, MAX_THUMBNAIL_BYTES)) {
                    try {
                        file.readBytes().also { file.setLastModified(System.currentTimeMillis()) }
                    } catch (_: IOException) {
                        null
                    }
                } else null
            }
        }
        if (cached != null) {
            withContext(Dispatchers.Default) { decode(cached) }?.let { bitmap ->
                memory.put(hash, bitmap)
                return bitmap
            }
        }

        val original = load()
        val bitmap = withContext(Dispatchers.Default) { decode(original) } ?: throw ProtocolFailure(FailureReason.BAD_MEDIA)
        memory.put(hash, bitmap)
        if (original.size <= diskLimitBytes) {
            withContext(Dispatchers.IO) {
                disk.withLock { store(file, original) }
            }
        }
        return bitmap
    }

    /** Large previews share the decode budget and stay outside the thumbnail cache. */
    suspend fun decodePreview(bytes: ByteArray): Bitmap = withContext(Dispatchers.Default) {
        decode(bytes, FujiUsbSession.MAX_JPEG_PREVIEW_BYTES.toLong()) ?: throw ProtocolFailure(FailureReason.BAD_MEDIA)
    }

    private fun decode(bytes: ByteArray, maxEncodedBytes: Long = MAX_THUMBNAIL_BYTES): Bitmap? {
        if (bytes.isEmpty() || bytes.size > maxEncodedBytes) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val pixels = options.outWidth.toLong() * options.outHeight
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = 1
        while (pixels / options.inSampleSize / options.inSampleSize > MEMORY_LIMIT_BYTES / 4L) {
            options.inSampleSize *= 2
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun store(file: File, bytes: ByteArray) {
        try {
            if (!directory.isDirectory && !directory.mkdirs()) return
            val writing = File.createTempFile("thumbnail-", ".tmp", directory)
            try {
                writing.writeBytes(bytes)
                Files.move(writing.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                writing.delete()
            }
            trimDisk()
        } catch (_: IOException) {
            // The application cache can be evicted externally or be temporarily full.
        }
    }

    private fun trimDisk() {
        val files = directory.listFiles { item -> item.extension == "jpg" }.orEmpty()
        var remaining = files.sumOf { it.length() }
        for (entry in files.sortedBy { it.lastModified() }) {
            if (remaining <= diskLimitBytes) break
            val length = entry.length()
            if (entry.delete()) remaining -= length
        }
    }

    companion object {
        const val MEMORY_LIMIT_BYTES = 64 * 1024 * 1024
        private const val MAX_THUMBNAIL_BYTES = 8L * 1024 * 1024
    }
}
