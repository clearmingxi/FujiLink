package com.fujilink.data.storage

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.core.protocol.transfer.VerifiedPart
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaStorePublisherTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var provider: TestMediaProvider
    private lateinit var resolver: ContentResolver

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        provider = TestMediaProvider(temporary.newFolder("published"))
        provider.attachInfo(context, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        resolver = context.contentResolver
    }

    @Test
    fun reusedCameraNamesProduceDistinctPublishedRowsAndRememberedUrisAreIdempotent() = runBlocking<Unit> {
        val publisher = MediaStorePublisher(resolver) { 200_000_000L }
        val original = part(1)
        val formattedCard = part(2)
        val thirdCard = part(3)
        val uri1 = publisher.publish(original, "DSCF0001.JPG", MediaKind.JPG, PublicationJournal(null) {})
        var pending: String? = null
        val uri2 = publisher.publish(formattedCard, "DSCF0001.JPG", MediaKind.JPG, PublicationJournal(null) {
            pending = it
            assertTrue(provider.rows.getValue(Uri.parse(it)).pending)
        })
        val uri3 = publisher.publish(thirdCard, "DSCF0001.JPG", MediaKind.JPG, PublicationJournal(null) {})
        val reserved = MediaStorePublisher(resolver) { 0 }
        assertEquals(uri2, reserved.publish(formattedCard, "DSCF0001.JPG", MediaKind.JPG, PublicationJournal(pending) {
            error("already published URI should be recovered")
        }))
        assertEquals(listOf("DSCF0001.JPG", "DSCF0001_1.JPG", "DSCF0001_2.JPG"), provider.rows.values.map { it.name })
        for ((uri, part) in listOf(uri1 to original, uri2 to formattedCard, uri3 to thirdCard)) {
            val stored = provider.rows.getValue(Uri.parse(uri))
            assertContentEquals(part.file.readBytes(), stored.file.readBytes())
            assertFalse(stored.pending)
            assertEquals("Pictures/FujiLink/", stored.path)
            assertTrue(stored.writtenWhilePending)
        }
    }

    @Test
    fun rafFallsBackAfterPendingImagesWriteFailsAndMovChecksSpaceBeforeInsert() = runBlocking<Unit> {
        provider.rejectRafImages = true
        val publisher = MediaStorePublisher(resolver) { 200_000_000L }
        val original = part(4)
        val raf = publisher.publish(original, "DSCF0001.RAF", MediaKind.RAF, PublicationJournal(null) {})
        val row = provider.rows.getValue(Uri.parse(raf))
        assertEquals(listOf("Pictures/FujiLink/", "Download/FujiLink/"), provider.attemptedPaths)
        assertEquals("Download/FujiLink/", row.path)
        assertEquals("image/x-fuji-raf", row.mime)
        assertEquals(1, provider.rows.size)
        assertFalse(row.pending)

        val noSpace = MediaStorePublisher(resolver) { original.length + 99_999_999L }
        val error = assertFailsWith<ProtocolFailure> {
            noSpace.publish(original, "DSCF0001.MOV", MediaKind.MOV, PublicationJournal(null) {})
        }
        assertEquals(FailureReason.STORAGE_LOW, error.reason)
        assertEquals(2, provider.attemptedPaths.size)
        val mov = publisher.publish(original, "DSCF0001.MOV", MediaKind.MOV, PublicationJournal(null) {})
        assertEquals("Movies/FujiLink/", provider.rows.getValue(Uri.parse(mov)).path)
    }

    @Test
    fun providerConflictAtPublicationStillGetsANumberedName() = runBlocking<Unit> {
        val publisher = MediaStorePublisher(resolver) { 200_000_000L }
        provider.renameOnPublish = "DSCF0001 (1).JPG"
        val original = part(5)
        val uri = publisher.publish(original, "DSCF0001.JPG", MediaKind.JPG, PublicationJournal(null) {})
        val row = provider.rows.getValue(Uri.parse(uri))
        assertEquals("DSCF0001_1.JPG", row.name)
        assertContentEquals(original.file.readBytes(), row.file.readBytes())
        assertEquals(1, provider.rows.size)
    }

    @Test
    fun existsTracksMediaStorePresenceAndRejectsTrashedDeletedOrMissingBackingFile() = runBlocking<Unit> {
        val publisher = MediaStorePublisher(resolver) { 200_000_000L }
        val trashedUri = publisher.publish(part(6), "DSCF0009.JPG", MediaKind.JPG, PublicationJournal(null) {})
        val deletedUri = publisher.publish(part(7), "DSCF0010.JPG", MediaKind.JPG, PublicationJournal(null) {})
        val orphanedUri = publisher.publish(part(8), "DSCF0011.JPG", MediaKind.JPG, PublicationJournal(null) {})
        assertTrue(publisher.exists(trashedUri))
        assertTrue(publisher.exists(deletedUri))
        assertTrue(publisher.exists(orphanedUri))

        // Android Photos Trash keeps the MediaStore row at its item URI with IS_TRASHED = 1.
        provider.rows.getValue(Uri.parse(trashedUri)).trashed = true
        assertFalse(publisher.exists(trashedUri))

        // Removing the backing file without updating MediaStore must also invalidate existence.
        assertTrue(provider.rows.getValue(Uri.parse(orphanedUri)).file.delete())
        assertFalse(publisher.exists(orphanedUri))

        provider.allowExternalDelete = true
        assertEquals(1, resolver.delete(Uri.parse(deletedUri), null, null))
        assertFalse(publisher.exists(deletedUri))
        assertFalse(publisher.exists("not-a-content-uri"))
    }

    private suspend fun part(marker: Int): VerifiedPart {
        val bytes = ByteArray(1_000) { marker.toByte() }
        return VerifiedPart(temporary.newFile().apply { writeBytes(bytes) }, bytes.size.toLong(), 0,
            MediaValidation.sha256(bytes.inputStream()))
    }

    private class TestMediaProvider(private val files: File) : ContentProvider() {
        data class Row(
            var name: String,
            val path: String,
            val mime: String,
            val file: File,
            var pending: Boolean,
            var trashed: Boolean = false,
            var writtenWhilePending: Boolean = false,
        )

        val rows = linkedMapOf<Uri, Row>()
        val attemptedPaths = mutableListOf<String>()
        var rejectRafImages = false
        var renameOnPublish: String? = null
        var allowExternalDelete = false
        private var id = 0L

        override fun onCreate() = true

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val requested = requireNotNull(values)
            val path = requested.getAsString(MediaStore.MediaColumns.RELATIVE_PATH)
            val name = requested.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            attemptedPaths += path
            assertTrue(requested.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1)
            val result = ContentUris.withAppendedId(uri, ++id)
            rows[result] = Row(name, path, requested.getAsString(MediaStore.MediaColumns.MIME_TYPE),
                File(files, id.toString()), pending = true)
            return result
        }

        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?,
        ): Cursor = queryRows(uri, projection, selectionArgs)

        override fun query(
            uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancellationSignal: CancellationSignal?,
        ): Cursor = queryRows(uri, projection, queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS))

        private fun queryRows(uri: Uri, projection: Array<out String>?, args: Array<out String>?): Cursor {
            val selected = if (args == null) rows.filterKeys { it == uri } else {
                rows.filter { (key, row) ->
                    key.pathSegments.dropLast(1) == uri.pathSegments && row.path == args[0] &&
                        row.name.equals(args[1], ignoreCase = true)
                }
            }
            val columns = requireNotNull(projection).toList().toTypedArray()
            return MatrixCursor(columns).also { cursor ->
                for ((key, row) in selected) cursor.addRow(columns.map { column ->
                    when (column) {
                        MediaStore.MediaColumns._ID -> ContentUris.parseId(key)
                        MediaStore.MediaColumns.DISPLAY_NAME -> row.name
                        MediaStore.MediaColumns.IS_PENDING -> if (row.pending) 1 else 0
                        MediaStore.MediaColumns.IS_TRASHED -> if (row.trashed) 1 else 0
                        else -> error("unexpected projection")
                    }
                })
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val row = rows[uri] ?: throw FileNotFoundException()
            if ('w' in mode) {
                assertTrue(row.pending)
                if (rejectRafImages && row.mime == MediaKind.RAF.mime && row.path.startsWith("Pictures/")) {
                    throw FileNotFoundException()
                }
                row.writtenWhilePending = true
            }
            return ParcelFileDescriptor.open(row.file, ParcelFileDescriptor.parseMode(mode))
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = rows[uri] ?: return 0
            if (values?.containsKey(MediaStore.MediaColumns.DISPLAY_NAME) == true) {
                row.name = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
                return 1
            }
            assertTrue(row.pending && row.writtenWhilePending && row.file.length() > 0)
            assertEquals(0, values?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            renameOnPublish?.let { row.name = it }
            row.pending = false
            return 1
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            val row = rows[uri] ?: return 0
            if (!allowExternalDelete) assertTrue(row.pending)
            rows.remove(uri)
            row.file.delete()
            return 1
        }

        override fun getType(uri: Uri): String? = rows[uri]?.mime
    }
}
