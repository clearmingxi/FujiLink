package com.fujilink.data.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.core.protocol.transfer.PartFileTransfer
import com.fujilink.core.protocol.transfer.VerifiedPart
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

fun interface MediaPublisher {
    suspend fun publish(part: VerifiedPart, name: String, kind: MediaKind, journal: PublicationJournal): String
    suspend fun discardPending(uri: String) = Unit
    suspend fun exists(uri: String): Boolean = true
}

class PublicationJournal(val savedUri: String?, val remember: suspend (String) -> Unit)

internal class MediaStorePublisher(
    private val resolver: ContentResolver,
    private val availableBytes: () -> Long,
) : MediaPublisher {
    constructor(context: Context) : this(
        context.contentResolver,
        {
            val output = context.getExternalFilesDir(null) ?: throw ProtocolFailure(FailureReason.STORAGE_IO)
            StatFs(output.path).availableBytes
        },
    )

    private val publication = Mutex()

    override suspend fun publish(
        part: VerifiedPart,
        name: String,
        kind: MediaKind,
        journal: PublicationJournal,
    ): String = publication.withLock {
        withContext(Dispatchers.IO) {
            try {
                val previous = journal.savedUri?.let { recover(Uri.parse(it), part, name, kind) }
                if (previous != null) return@withContext previous.toString()
            } catch (_: SecurityException) {
                // A changed MediaStore permission can invalidate the last URI. Recheck available destinations.
            } catch (_: IllegalArgumentException) {
                // The previous row or volume may have disappeared.
            }

            var rejected: ProtocolFailure? = null
            for (bucket in destinations(kind)) {
                try {
                    return@withContext publishTo(bucket, part, name, kind, journal).toString()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: ProtocolFailure) {
                    if (failure.reason == FailureReason.STORAGE_LOW) throw failure
                    rejected = failure
                } catch (_: IOException) {
                    rejected = ProtocolFailure(FailureReason.STORAGE_IO)
                } catch (_: SecurityException) {
                    rejected = ProtocolFailure(FailureReason.MEDIA_REJECTED)
                } catch (_: IllegalArgumentException) {
                    rejected = ProtocolFailure(FailureReason.MEDIA_REJECTED)
                } catch (_: IllegalStateException) {
                    rejected = ProtocolFailure(FailureReason.MEDIA_REJECTED)
                }
            }
            throw rejected ?: ProtocolFailure(FailureReason.MEDIA_REJECTED)
        }
    }

    private suspend fun publishTo(
        bucket: Bucket,
        part: VerifiedPart,
        originalName: String,
        kind: MediaKind,
        journal: PublicationJournal,
    ): Uri {
        for (suffix in 0..MAX_SUFFIX) {
            currentCoroutineContext().ensureActive()
            val name = displayName(originalName, suffix)
            val existing = matchingRows(bucket, name)
            if (existing.isNotEmpty()) {
                existing.firstOrNull { !it.pending && safelyMatches(it.uri, part) }?.let { return it.uri }
                continue
            }

            PartFileTransfer.requirePublicationSpace(part.length, availableBytes())
            val uri = resolver.insert(bucket.collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, bucket.path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
            var published = false
            try {
                val inserted = row(uri) ?: throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
                if (!inserted.pending) throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
                // A row outside this app's visibility can still cause the provider to allocate a different name.
                if (!inserted.name.equals(name, ignoreCase = true)) continue
                journal.remember(uri.toString())
                writePart(uri, part)
                verify(uri, part)
                currentCoroutineContext().ensureActive()
                commit(uri)
                published = true
                restoreNumberedName(uri, bucket, originalName)
                return uri
            } finally {
                if (!published) runCatching { deleteIfPending(uri) }
            }
        }
        throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
    }

    private fun commit(uri: Uri) {
        val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        val updated = try {
            resolver.update(uri, ready, null, null)
        } catch (failure: RuntimeException) {
            if (runCatching { row(uri)?.pending == false }.getOrDefault(false)) return
            throw failure
        }
        if (updated != 1 && row(uri)?.pending != false) throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
    }

    private suspend fun recover(uri: Uri, part: VerifiedPart, name: String, kind: MediaKind): Uri? {
        val previous = row(uri) ?: return null
        if (!previous.pending) {
            if (!safelyMatches(uri, part)) return null
            destinations(kind).firstOrNull { it.collection.pathSegments == uri.pathSegments.dropLast(1) }
                ?.let { restoreNumberedName(uri, it, name) }
            return uri
        }
        // Only the URI previously reserved by this job is eligible for cleanup.
        resolver.delete(uri, null, null)
        return null
    }

    private suspend fun restoreNumberedName(uri: Uri, bucket: Bucket, original: String) {
        // Android can allocate a new name when moving a pending file into its visible path.
        // Rename this same, fully published row if a scoped-storage conflict surfaced at commit.
        try {
            val actual = row(uri)?.name ?: return
            val requested = PROVIDER_SUFFIX.replace(actual, "")
            if (requested == actual) return
            val priorSuffix = if (requested.equals(displayName(original, 0), ignoreCase = true)) 0 else {
                requested.substringBeforeLast('.').substringAfterLast('_').toIntOrNull()
                    ?.takeIf { it in 1..MAX_SUFFIX && requested.equals(displayName(original, it), ignoreCase = true) }
                    ?: return
            }
            for (suffix in priorSuffix + 1..MAX_SUFFIX) {
                currentCoroutineContext().ensureActive()
                val candidate = displayName(original, suffix)
                if (matchingRows(bucket, candidate).isNotEmpty()) continue
                val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, candidate) }
                if (resolver.update(uri, values, null, null) != 1) return
                if (row(uri)?.name.equals(candidate, ignoreCase = true)) return
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // A rejected rename leaves the byte-verified file under its provider-assigned unique name.
        }
    }

    override suspend fun discardPending(uri: String) {
        withContext(Dispatchers.IO) {
            publication.withLock { runCatching { deleteIfPending(Uri.parse(uri)) } }
        }
    }

    override suspend fun exists(uri: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val parsed = Uri.parse(uri)
            val visible = resolver.query(parsed, EXISTS_PROJECTION, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val pendingIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val trashedIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED)
                (pendingIdx < 0 || cursor.getInt(pendingIdx) == 0) &&
                    (trashedIdx < 0 || cursor.getInt(trashedIdx) == 0)
            } == true
            if (!visible) return@withContext false
            resolver.openFileDescriptor(parsed, "r")?.use { it.statSize != 0L } == true
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun deleteIfPending(uri: Uri) {
        if (row(uri)?.pending == true) resolver.delete(uri, null, null)
    }

    private suspend fun writePart(uri: Uri, part: VerifiedPart) {
        val descriptor = resolver.openFileDescriptor(uri, "w")
            ?: throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { stream ->
            part.file.inputStream().use { input ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val size = input.read(buffer)
                    if (size < 0) break
                    stream.write(buffer, 0, size)
                }
            }
            stream.fd.sync()
        }
    }

    private suspend fun safelyMatches(uri: Uri, part: VerifiedPart): Boolean = try {
        verify(uri, part)
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private suspend fun verify(uri: Uri, part: VerifiedPart) {
        val length = resolver.openFileDescriptor(uri, "r")?.use { it.statSize }
            ?: throw ProtocolFailure(FailureReason.MEDIA_REJECTED)
        if (length >= 0 && length != part.length) throw ProtocolFailure(FailureReason.LENGTH_MISMATCH)
        val digest = resolver.openInputStream(uri)?.use { MediaValidation.sha256(it) }
        if (digest != part.sha256) throw ProtocolFailure(FailureReason.SHA256_MISMATCH)
    }

    private fun row(uri: Uri): Row? =
        resolver.query(uri, PROJECTION, pendingQuery(), null)?.use {
            if (it.moveToFirst()) Row(uri, it.getString(1), it.getInt(2) == 1) else null
        }

    private fun matchingRows(bucket: Bucket, name: String): List<Row> =
        resolver.query(bucket.collection, PROJECTION, pendingQuery().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ? COLLATE NOCASE",
            )
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(bucket.path, name))
        }, null)?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    add(Row(ContentUris.withAppendedId(bucket.collection, rows.getLong(0)), rows.getString(1), rows.getInt(2) == 1))
                }
            }
        }.orEmpty()

    private fun pendingQuery() = Bundle().apply {
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
    }

    private data class Bucket(val collection: Uri, val path: String)
    private data class Row(val uri: Uri, val name: String, val pending: Boolean)

    private fun destinations(kind: MediaKind): List<Bucket> {
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val images = Bucket(MediaStore.Images.Media.getContentUri(volume), "${Environment.DIRECTORY_PICTURES}/FujiLink/")
        return when (kind) {
            MediaKind.JPG -> listOf(images)
            MediaKind.RAF -> listOf(images, Bucket(
                MediaStore.Downloads.getContentUri(volume), "${Environment.DIRECTORY_DOWNLOADS}/FujiLink/",
            ))
            MediaKind.MOV -> listOf(Bucket(
                MediaStore.Video.Media.getContentUri(volume), "${Environment.DIRECTORY_MOVIES}/FujiLink/",
            ))
        }
    }

    companion object {
        private const val MAX_SUFFIX = 9_999
        private val PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING,
        )
        private val EXISTS_PROJECTION = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED,
        )
        private val INVALID_STEM = Regex("""[\p{Cntrl}"*/:<>?\\|]""")
        private val PROVIDER_SUFFIX = Regex(""" \(\d+\)(?=\.[^.]+$)""")

        private fun displayName(original: String, suffix: Int): String {
            val extension = original.substringAfterLast('.')
            var stem = INVALID_STEM.replace(original.substringBeforeLast('.'), "_").trim(' ', '.')
                .ifBlank { "FujiLink" }
            val ending = if (suffix == 0) ".$extension" else "_$suffix.$extension"
            while ((stem + ending).toByteArray(Charsets.UTF_8).size > 200) {
                stem = stem.dropLast(Character.charCount(stem.codePointBefore(stem.length)))
            }
            return stem + ending
        }
    }
}
