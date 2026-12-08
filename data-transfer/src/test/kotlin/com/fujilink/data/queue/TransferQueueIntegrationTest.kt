package com.fujilink.data.queue

import androidx.room.Room
import com.fujilink.core.protocol.FakeFujiCamera
import com.fujilink.core.protocol.FakeGattTransport
import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.ptp.AssociatedCameraNetwork
import com.fujilink.core.protocol.ptp.FujiWifiLink
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.core.protocol.ptp.WifiSocketRequest
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.core.protocol.transfer.VerifiedPart
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.FujiLinkDatabase
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import com.fujilink.data.dedup.FiveFieldDedupEngine
import com.fujilink.data.storage.MediaPublisher
import com.fujilink.data.storage.PublicationJournal
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TransferQueueIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun wifiBatchRecoversThroughBleAndWarmsAnAlignedCheckpointOnItsNewHandle() = runBlocking<Unit> {
        withTimeout(35_000L) {
            val firstHandle = 11u
            val secondHandle = 12u
            val resumedHandle = 91u
            val otherNewHandle = 92u
            val decoyHandle = 93u
            val block = CameraCapabilityProfile.WIFI_CHUNK_BYTES
            val focus = FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg(block + 731))
            val other = FakeFujiCamera.CameraObject("DSCF0002.JPG", FakeFujiCamera.jpeg(2_101))
            val decoy = focus.copy(bytes = FakeFujiCamera.jpeg(5_100))
            val first = FakeFujiCamera(
                mapOf(firstHandle to focus, secondHandle to other),
                faults = setOf(FakeFujiCamera.Fault.TCP_DROP, FakeFujiCamera.Fault.CATALOG_PREVIEW_SIZE),
            ).apply { dropAtOffset = block.toLong() }
            val next = FakeFujiCamera(
                mapOf(resumedHandle to focus, otherNewHandle to other, decoyHandle to decoy),
                faults = setOf(FakeFujiCamera.Fault.COLD_REBOOT, FakeFujiCamera.Fault.CATALOG_PREVIEW_SIZE),
            )
            val directory = temporary.newFolder("wifi-parts")
            val database = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(), FujiLinkDatabase::class.java,
            ).build()
            val owner = Owner(this, database, directory)
            val ble = CopyOnWriteArrayList<FakeGattTransport>()
            val connections = ArrayDeque(listOf(first, next))
            try {
                owner.connection.connectWifi("camera", buildLink = { phase ->
                    FujiWifiLink(
                        openBle = {
                            phase(ConnectionState.BleConnecting)
                            FujiBleWorkflow(FakeGattTransport().also { ble += it })
                        },
                        associate = {
                            phase(ConnectionState.WifiJoining)
                            object : AssociatedCameraNetwork {
                                override suspend fun openSocket(request: WifiSocketRequest) =
                                    connections.removeFirst().connect()
                                override fun close() = Unit
                            }
                        },
                    )
                })
                val ready = owner.ready()
                assertEquals(listOf(secondHandle, firstHandle), owner.connection.handles.value)
                val batch = owner.queue.enqueue(ready, listOf(firstHandle, secondHandle))
                assertEquals(0, batch.duplicates)
                assertEquals(2, batch.jobIds.size)
                owner.queue.state.filterIsInstance<TransferState.WaitingReconnect>().first()
                val checkpoint = database.transferJobs().find(batch.jobIds.first())!!
                assertEquals(block.toLong(), checkpoint.bytesTransferred)
                assertEquals(0L, checkpoint.bytesTransferred % 512)
                assertEquals(focus.bytes.size.toLong(), checkpoint.expectedSize)
                assertEquals(JobStatus.QUEUED, checkpoint.status)
                assertEquals(block.toLong(), File(checkpoint.partFilePath).length())

                val finished = owner.awaitCompleted(batch.jobIds)
                owner.queue.state.filterIsInstance<TransferState.Completed>().first { it.batchId == batch.batchId }
                val current = owner.ready()
                assertNotEquals(ready.sessionId, current.sessionId)
                assertEquals(listOf(decoyHandle, otherNewHandle, resumedHandle), owner.connection.handles.value)
                assertEquals(resumedHandle.toLong(), finished.first().sessionHandle)
                assertEquals(otherNewHandle.toLong(), finished.last().sessionHandle)
                assertContentEquals(focus.bytes, owner.publications.first { it.name == focus.name }.bytes)
                assertContentEquals(other.bytes, owner.publications.first { it.name == other.name }.bytes)
                assertEquals(0, directory.listFiles()!!.size)
                assertEquals(2, ble.size)
                assertTrue(ble.all { gatt -> gatt.writes.count { it.first == FujiGatt.LAUNCH } == 1 })
                assertTrue(connections.isEmpty())
                assertEquals(1, first.propertyWrites.count { it.property == 0xd227u && it.value == 1u })

                val resumed = next.commands.filter { it.opcode == 0x101B && it.params.first() == resumedHandle }
                assertEquals(listOf(block.toUInt(), 0u, block.toUInt()), resumed.map { it.params[1] })
                assertEquals(512u, resumed[1].params[2])
                assertTrue(FakeFujiCamera.Fault.COLD_REBOOT in next.observedFaults)
                assertTrue(next.commands.none { it.opcode == 0x101B && it.params.first() == decoyHandle })

                val again = owner.queue.enqueue(current, listOf(resumedHandle))
                assertEquals(1, again.duplicates)
                assertTrue(again.jobIds.isEmpty())
                val newCardImport = owner.queue.enqueue(current, listOf(decoyHandle))
                assertEquals(0, newCardImport.duplicates)
                owner.awaitCompleted(newCardImport.jobIds)
                assertContentEquals(decoy.bytes, owner.publications.last().bytes)
                owner.connection.disconnect()
                assertEquals(1, next.closeWriteAttempts)
            } finally {
                owner.close()
            }
        }
    }

    @Test
    fun roomReopenResumesOnlyCommittedBytesPreservesPausedJobsAndSupportsRetryAndCancel() = runBlocking<Unit> {
        withTimeout(20_000L) {
            val context = RuntimeEnvironment.getApplication()
            val name = "queue-restart-test.db"
            context.deleteDatabase(name)
            val directory = temporary.newFolder("usb-parts")
            val interruptedFile = FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg(2_200))
            val pausedFile = FakeFujiCamera.CameraObject("DSCF0002.JPG", FakeFujiCamera.jpeg(1_079))
            val cancelledFile = FakeFujiCamera.CameraObject("DSCF0003.JPG", FakeFujiCamera.jpeg(1_800))
            val interrupted = persistedJob(directory, interruptedFile, JobStatus.DOWNLOADING, checkpoint = 512)
            val paused = persistedJob(directory, pausedFile, JobStatus.PAUSED)
            val cancelled = persistedJob(directory, cancelledFile, JobStatus.QUEUED)
            fun openDatabase() = Room.databaseBuilder(context, FujiLinkDatabase::class.java, name).build()
            val previous = openDatabase()
            try {
                listOf(interrupted, paused, cancelled).forEach { previous.transferJobs().insert(it) }
                File(interrupted.partFilePath).writeBytes(interruptedFile.bytes.copyOf(512) + ByteArray(741) { 9 })
                File(cancelled.partFilePath).writeBytes(byteArrayOf(1, 2))
            } finally {
                previous.close()
            }
            val database = openDatabase()
            val owner = Owner(this, database, directory)
            val camera = FakeFujiCamera(
                mapOf(81u to interruptedFile, 82u to pausedFile, 83u to cancelledFile),
                mode = FakeFujiCamera.Mode.USB,
                faults = setOf(FakeFujiCamera.Fault.USB_ZERO_LENGTH_PACKET),
            )
            try {
                assertTrue(owner.queue.cancel(cancelled.jobId))
                assertFalse(File(cancelled.partFilePath).exists())
                owner.connection.connectUsb("camera", openTransport = camera::connect)
                owner.ready()
                owner.awaitCompleted(listOf(interrupted.jobId))
                assertEquals(JobStatus.PAUSED, database.transferJobs().find(paused.jobId)?.status)
                assertEquals(1, owner.publications.size)
                assertContentEquals(interruptedFile.bytes, owner.publications.single().bytes)
                assertEquals(
                    listOf(81u, 512u, (interruptedFile.bytes.size - 512).toUInt()),
                    camera.commands.first { it.opcode == 0x101B }.params,
                )

                assertTrue(owner.queue.retry(paused.jobId))
                val done = owner.awaitCompleted(listOf(paused.jobId)).single()
                assertEquals(1, done.retryCount)
                assertEquals(JobStatus.CANCELLED, database.transferJobs().find(cancelled.jobId)?.status)
                assertContentEquals(pausedFile.bytes, owner.publications.last().bytes)
                owner.connection.disconnect()
                assertEquals(1, camera.closeWriteAttempts)
            } finally {
                owner.close()
                context.deleteDatabase(name)
            }
        }
    }

    @Test
    fun pausingAnIssuedUsbChunkKeepsTheCheckpointForManualRetry() = runBlocking<Unit> {
        withTimeout(20_000L) {
            val block = CameraCapabilityProfile.USB_CHUNK_BYTES
            val obj = FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg(block + 811))
            val camera = FakeFujiCamera(mapOf(8u to obj), mode = FakeFujiCamera.Mode.USB)
            val database = Room.inMemoryDatabaseBuilder(
                RuntimeEnvironment.getApplication(), FujiLinkDatabase::class.java,
            ).build()
            val owner = Owner(this, database, temporary.newFolder("paused-parts"))
            val firstRead = CompletableDeferred<Unit>()
            val releaseRead = CompletableDeferred<Unit>()
            val usb = camera.connect()
            val slow = object : PtpByteTransport by usb {
                override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
                    usb.writeAll(bytes, timeoutMs)
                    val opcode = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(6).toInt()
                    if (opcode == 0x101B && firstRead.complete(Unit)) releaseRead.await()
                }
            }
            try {
                owner.connection.connectUsb("camera", openTransport = { slow })
                val jobId = owner.queue.enqueue(owner.ready(), listOf(8u)).jobIds.single()
                firstRead.await()
                assertTrue(owner.queue.pause(jobId))
                releaseRead.complete(Unit)
                owner.queue.state.filterIsInstance<TransferState.Paused>().first()
                assertEquals(block.toLong(), database.transferJobs().find(jobId)?.bytesTransferred)
                assertTrue(owner.publications.isEmpty())

                assertTrue(owner.queue.retry(jobId))
                owner.awaitCompleted(listOf(jobId))
                assertContentEquals(obj.bytes, owner.publications.single().bytes)
                assertEquals(listOf(0u, block.toUInt()), camera.commands.filter { it.opcode == 0x101B }.map { it.params[1] })
            } finally {
                releaseRead.complete(Unit)
                owner.close()
            }
        }
    }

    @Test
    fun externallyDeletedMediaIsReconciledAndAllowsRedownloadWhileInterruptedErrorsClearOnPreparing() = runBlocking<Unit> {
        withTimeout(20_000L) {
            val context = RuntimeEnvironment.getApplication()
            val name = "deleted-media-reconcile.db"
            context.deleteDatabase(name)
            val aliveObj = FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg(1_500))
            val deletedObj = FakeFujiCamera.CameraObject("DSCF0002.JPG", FakeFujiCamera.jpeg(1_700))
            val parts = temporary.newFolder("reconcile-parts")
            val aliveUris = mutableSetOf<String>()
            val publisher = object : MediaPublisher {
                private var count = 0
                override suspend fun publish(part: VerifiedPart, name: String, kind: MediaKind, journal: PublicationJournal): String {
                    val uri = "content://transfer-test/${++count}"
                    aliveUris += uri
                    journal.remember(uri)
                    return uri
                }

                override suspend fun exists(uri: String): Boolean = uri in aliveUris
            }
            val database = Room.databaseBuilder(context, FujiLinkDatabase::class.java, name).build()
            val lifetime = SupervisorJob(coroutineContext[Job])
            val scope = CoroutineScope(lifetime + Dispatchers.Default)
            val connection = ConnectionCoordinator(scope)
            val queue = TransferQueueManager(scope, database, connection, parts, publisher)
            val camera = FakeFujiCamera(mapOf(1u to aliveObj, 2u to deletedObj), mode = FakeFujiCamera.Mode.USB)
            try {
                connection.connectUsb("camera", openTransport = camera::connect)
                val ready = connection.state.filterIsInstance<ConnectionState.Ready>().first()
                val first = queue.enqueue(ready, listOf(1u, 2u))
                assertEquals(2, first.jobIds.size)
                val completed = queue.progress.first { jobs ->
                    first.jobIds.all { id -> jobs.any { it.jobId == id && it.status == JobStatus.COMPLETED } }
                }
                val deletedJob = completed.single { it.fileName == deletedObj.name }
                aliveUris.remove(deletedJob.publishedUri)

                // Reconcile drops only the deleted row from both import_history and completed jobs.
                queue.reconcilePublishedMedia()
                val remaining = queue.progress.first { jobs -> jobs.none { it.jobId == deletedJob.jobId } }
                assertEquals(listOf(aliveObj.name), remaining.map { it.fileName })
                assertEquals(1, queue.observeImportedMedia("camera").first().size)

                // Re-enqueuing both skips only the still-present photo and re-downloads the deleted one.
                val redownload = queue.enqueue(ready, listOf(1u, 2u))
                assertEquals(1, redownload.duplicates)
                assertEquals(1, redownload.jobIds.size)
                queue.progress.first { jobs ->
                    redownload.jobIds.all { id -> jobs.any { it.jobId == id && it.status == JobStatus.COMPLETED } }
                }

                // Also verify enqueue clears stale history directly even before reconcilePublishedMedia runs.
                val secondDeleted = queue.progress.first().single { it.jobId == redownload.jobIds.single() }
                aliveUris.remove(secondDeleted.publishedUri)
                val immediate = queue.enqueue(ready, listOf(2u))
                assertEquals(0, immediate.duplicates)
                assertEquals(1, immediate.jobIds.size)
                queue.progress.first { jobs ->
                    immediate.jobIds.all { id -> jobs.any { it.jobId == id && it.status == JobStatus.COMPLETED } }
                }
            } finally {
                connection.disconnect()
                lifetime.cancelAndJoin()
                database.close()
                context.deleteDatabase(name)
            }
        }
    }

    @Test
    fun recoverInterruptedClearsErrorWhenReconnectEntersPreparing() = runBlocking<Unit> {
        withTimeout(20_000L) {
            val context = RuntimeEnvironment.getApplication()
            val name = "clear-interrupted-test.db"
            context.deleteDatabase(name)
            val parts = temporary.newFolder("interrupted-parts")
            val obj = FakeFujiCamera.CameraObject("DSCF0001.JPG", FakeFujiCamera.jpeg(1_600))
            val interrupted = persistedJob(parts, obj, JobStatus.DOWNLOADING, checkpoint = 0)
            fun openDb() = Room.databaseBuilder(context, FujiLinkDatabase::class.java, name).build()
            val previous = openDb()
            try {
                previous.transferJobs().insert(interrupted)
            } finally {
                previous.close()
            }
            val db = openDb()
            val owner = Owner(this, db, parts)
            val gate = CompletableDeferred<Unit>()
            val usb = FakeFujiCamera(mapOf(10u to obj), mode = FakeFujiCamera.Mode.USB)
            val delegate = usb.connect()
            val gated = object : PtpByteTransport by delegate {
                override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
                    delegate.writeAll(bytes, timeoutMs)
                    val opcode = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(6).toInt()
                    if (opcode == 0x1008) gate.await()
                }
            }
            try {
                val queued = owner.queue.progress.first { jobs ->
                    jobs.any { it.jobId == interrupted.jobId && it.status == JobStatus.QUEUED }
                }.single()
                assertEquals(com.fujilink.core.protocol.error.FailureReason.PROCESS_INTERRUPTED, queued.errorCode)

                owner.connection.connectUsb("camera", openTransport = { gated })
                val preparing = owner.queue.progress.first { jobs ->
                    jobs.any { it.jobId == interrupted.jobId && it.status == JobStatus.PREPARING }
                }.single()
                assertEquals(null, preparing.errorCode)
                assertEquals(null, preparing.errorLayer)
            } finally {
                gate.complete(Unit)
                owner.close()
                context.deleteDatabase(name)
            }
        }
    }

    private suspend fun persistedJob(
        directory: File,
        obj: FakeFujiCamera.CameraObject,
        status: JobStatus,
        checkpoint: Long = 0,
    ): TransferJob {
        val old = PtpObjectInfo(1u, obj.name, obj.bytes.size.toLong(), obj.format, obj.storageId, obj.captureDate)
        val dedup = FiveFieldDedupEngine()
        val identity = dedup.identify("camera", old) { error("unexpected prefix") }
        val id = UUID.randomUUID().toString()
        return TransferJob(
            id, UUID.randomUUID().toString(), "camera", TransportMode.USB, old.handle.toLong(),
            identity.storageId, old.filename, old.format, old.size, old.captureDate, identity.captureTimeOrPrefixHash,
            dedup.fingerprint(identity), status, checkpoint, File(directory, "$id.part").path, createdAt = 1,
        )
    }

    private class Owner(parent: CoroutineScope, val db: FujiLinkDatabase, parts: File) {
        private val lifetime = SupervisorJob(parent.coroutineContext[Job])
        private val scope = CoroutineScope(lifetime + Dispatchers.Default)
        val connection = ConnectionCoordinator(scope)
        val publications = CopyOnWriteArrayList<Publication>()

        data class Publication(val name: String, val bytes: ByteArray)

        val queue = TransferQueueManager(scope, db, connection, parts, MediaPublisher { part, name, _, journal ->
            val bytes = part.file.readBytes()
            assertEquals(part.sha256, MediaValidation.sha256(bytes.inputStream()))
            publications += Publication(name, bytes)
            ("content://transfer-test/" + publications.size).also { journal.remember(it) }
        })

        suspend fun ready() = connection.state.filterIsInstance<ConnectionState.Ready>().first()

        suspend fun awaitCompleted(ids: List<String>): List<TransferJob> {
            val rows = queue.progress.first { jobs ->
                ids.all { id -> jobs.any { it.jobId == id && it.status == JobStatus.COMPLETED } }
            }
            return ids.map { id -> rows.single { it.jobId == id } }
        }

        suspend fun close() = withContext(NonCancellable) {
            lifetime.cancelAndJoin()
            db.close()
        }
    }
}
