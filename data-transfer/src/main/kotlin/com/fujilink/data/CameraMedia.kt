package com.fujilink.data

import android.graphics.Bitmap
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.queue.TransferQueueManager
import com.fujilink.data.storage.ThumbnailCacheManager

/** Shared session and cache entry point for the gallery and viewer. */
class CameraMedia(
    val connection: ConnectionCoordinator,
    val queue: TransferQueueManager,
    private val thumbnails: ThumbnailCacheManager,
) {
    suspend fun thumbnail(session: ConnectionState.Ready, handle: UInt, fromViewer: Boolean = false): Bitmap =
        thumbnails.getOrLoad("${session.sessionId}/$handle/L1") {
            if (fromViewer) connection.previewThumbnail(session, handle) else connection.thumbnail(session, handle)
        }

    suspend fun preview(session: ConnectionState.Ready, handle: UInt): Bitmap =
        thumbnails.decodePreview(connection.preview(session, handle))
}
