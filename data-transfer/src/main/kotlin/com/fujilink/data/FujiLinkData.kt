package com.fujilink.data

import android.content.Context
import android.hardware.usb.UsbDevice
import android.os.Build
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.CameraProfile
import com.fujilink.data.db.FujiLinkDatabase
import com.fujilink.data.db.ImportedMedia
import com.fujilink.data.diag.RedactedDiagnosticLogger
import com.fujilink.data.queue.TransferQueueManager
import com.fujilink.data.storage.MediaStorePublisher
import com.fujilink.data.storage.ThumbnailCacheManager
import com.fujilink.data.transport.AndroidCameraConnections
import com.fujilink.data.transport.AndroidUsbTransport
import com.fujilink.data.transport.AndroidWifiLocks
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow

/** Application-owned entry point for connection, queue, cache and diagnostics. */
class FujiLinkData(context: Context, parent: CoroutineScope) {
    private val app = context.applicationContext
    private val lifetime = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + lifetime)
    private val database = FujiLinkDatabase.open(app)

    val profiles = database.cameraProfiles()
    val diagnostics = RedactedDiagnosticLogger(database)
    val connection = ConnectionCoordinator(
        scope, diagnostics, romLabel = "Android ${Build.VERSION.RELEASE}", ioContext = Dispatchers.IO,
    )
    val thumbnails = ThumbnailCacheManager(app)
    val queue = TransferQueueManager(
        scope, database, connection, File(app.filesDir, "part"), MediaStorePublisher(app),
        transferResources = { mode -> if (mode == TransportMode.WIFI) AndroidWifiLocks.transfer(app) else null },
        diagnostics = diagnostics,
        workerContext = Dispatchers.IO,
    )
    val cameraMedia = CameraMedia(connection, queue, thumbnails)

    private val android = AndroidCameraConnections(app, connection, profiles)

    init {
        lifetime.invokeOnCompletion { database.close() }
    }

    /** Without a stored profile, scan and perform the initial OS pairing. */
    suspend fun connectWifi(cameraKey: String = UUID.randomUUID().toString()): String {
        android.connectWifi(profiles.find(cameraKey) ?: CameraProfile(cameraKey, "FUJIFILM"))
        return cameraKey
    }

    /** Discover again while keeping the key that identifies this camera's import history. */
    suspend fun pairWifi(cameraKey: String) {
        val saved = profiles.find(cameraKey)
        android.connectWifi(CameraProfile(cameraKey, saved?.displayName ?: "FUJIFILM", saved?.modelName, saved?.firmwareVersion))
    }

    fun observeImportedMedia(cameraKey: String): Flow<List<ImportedMedia>> = queue.observeImportedMedia(cameraKey)

    /** USB permission and the stable profile identity are supplied by the caller. */
    suspend fun connectUsb(cameraKey: String, device: UsbDevice) {
        android.connectUsb(profiles.find(cameraKey) ?: CameraProfile(cameraKey, "FUJIFILM"), device)
    }

    suspend fun attachedUsbCameras(): List<UsbDevice> = AndroidUsbTransport.cameras(app).also {
        connection.setUsbAttached(it.isNotEmpty())
    }

    suspend fun shutdown() = lifetime.cancelAndJoin()
}
