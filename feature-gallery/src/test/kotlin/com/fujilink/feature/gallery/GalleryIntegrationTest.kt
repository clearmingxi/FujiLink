package com.fujilink.feature.gallery

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.fujilink.core.protocol.FakeFujiCamera
import com.fujilink.core.protocol.FakeFujiCamera.CameraObject
import com.fujilink.core.protocol.FakeGattTransport
import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.ptp.AssociatedCameraNetwork
import com.fujilink.core.protocol.ptp.FujiWifiLink
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.WifiSocketRequest
import com.fujilink.data.CameraMedia
import com.fujilink.data.coordinator.CatalogRequestExpired
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.db.FujiLinkDatabase
import com.fujilink.data.queue.TransferQueueManager
import com.fujilink.data.storage.MediaPublisher
import com.fujilink.data.storage.ThumbnailCacheManager
import com.fujilink.feature.transfers.TransferGroup
import com.fujilink.feature.transfers.TransfersViewModel
import com.fujilink.feature.transfers.formatTransferTimestamp
import com.fujilink.feature.viewer.PreviewLevel
import com.fujilink.feature.viewer.ViewerViewModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GalleryIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun wifiCardLoadsOnlyTwentyVisibleAndTenNearbyHandlesThenHotRefreshes() = scenario {
        val camera = wifiCard(261)
        val ready = connectWifi(camera)
        val gallery = gallery()
        val initial = gallery.state.first { it.session == ready && it.days.isNotEmpty() }
        assertEquals(261, initial.days.single().cells.size)
        assertTrue(camera.catalogCommands().isEmpty())

        val visible = connection.handles.value.take(20)
        val window = connection.handles.value.take(30).toSet()
        gallery.updateViewport(ready.sessionId, visible, scrolling = false)
        gallery.images.first { it.keys == window }

        val commands = camera.catalogCommands()
        assertEquals(window, commands.filter { it.opcode == INFO }.map { it.params.single() }.toSet())
        assertEquals(window, commands.filter { it.opcode == THUMB }.map { it.params.single() }.toSet())
        assertEquals(30, commands.count { it.opcode == THUMB })
        assertEquals(60, commands.count { it.opcode == INFO }) // Describe and the mandatory cursor reset per thumbnail.
        assertTrue(camera.propertyWrites.filter { it.property == REAL_SIZE }.all { it.value == 0u })

        val d621Before = camera.commands.count { it.opcode == GET_PROP && it.params == listOf(OBJECT_HANDLES) }
        gallery.refresh()
        while (camera.commands.count { it.opcode == GET_PROP && it.params == listOf(OBJECT_HANDLES) } == d621Before) delay(10)
        assertEquals(d621Before + 1, camera.commands.count { it.opcode == GET_PROP && it.params == listOf(OBJECT_HANDLES) })
        assertEquals(commands, camera.catalogCommands())
    }

    @Test
    fun scrollFreezeExpiresQueuedP3AndOnlyDispatchesNewWindowAfterEightyMilliseconds() = scenario {
        val camera = wifiCard(100)
        val enteredWire = CompletableDeferred<Unit>()
        val finishIssuedCommand = CompletableDeferred<Unit>()
        val delegate = camera.connect()
        val gated = object : PtpByteTransport by delegate {
            override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
                delegate.writeAll(bytes, timeoutMs)
                val issued = camera.commands.lastOrNull()
                if (issued?.opcode == INFO && enteredWire.complete(Unit)) finishIssuedCommand.await()
            }
        }
        val ready = connectWifi(camera, gated)
        val gallery = gallery()
        gallery.state.first { it.session == ready }
        val order = connection.handles.value
        val old = order.take(10)
        val next = order.subList(50, 60)
        val expectedWindow = order.subList(40, 70).toSet()
        try {
            gallery.updateViewport(ready.sessionId, old, scrolling = false)
            enteredWire.await()
            coroutineScope {
                val expired = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { connection.thumbnail(ready, old.last()) }.exceptionOrNull()
                }
                gallery.updateViewport(ready.sessionId, next, scrolling = true)
                assertIs<CatalogRequestExpired>(expired.await())
            }
            finishIssuedCommand.complete(Unit)
            delay(120)
            assertEquals(listOf(old.first()), camera.catalogCommands().map { it.params.single() })

            val settledAt = nowMs()
            gallery.updateViewport(ready.sessionId, next, scrolling = false)
            gallery.images.first { it.keys == expectedWindow }
            val newCommands = camera.catalogCommands().drop(1)
            assertTrue(newCommands.first().atMs - settledAt >= GalleryViewModel.SCROLL_SETTLE_MS)
            assertEquals(expectedWindow, newCommands.map { it.params.single() }.toSet())
            assertTrue(newCommands.none { it.params.single() in old })
        } finally {
            finishIssuedCommand.complete(Unit)
        }
    }

    @Test
    fun selectedWifiBatchRefreshesOriginalSizesAndKeepsP3OutUntilPublicationFinishes() {
        val publishing = CompletableDeferred<Unit>()
        val finishPublication = CompletableDeferred<Unit>()
        scenario(publisher = MediaPublisher { part, name, _, _ ->
            assertTrue(part.length != CATALOG_SIZE)
            if (publishing.complete(Unit)) finishPublication.await()
            "content://fixture/$name"
        }) {
            val camera = wifiCard(90)
            val ready = connectWifi(camera)
            val gallery = gallery()
            gallery.state.first { it.session == ready }
            val order = connection.handles.value
            gallery.updateViewport(ready.sessionId, order.take(8), scrolling = false)
            gallery.images.first { it.size == 18 }
            val selection = order.take(2)
            val entries = gallery.state.first { state -> selection.all { handle -> state.cell(handle)?.media?.isNotEmpty() == true } }
            selection.forEach { gallery.toggleSelection(checkNotNull(entries.cell(it))) }
            val beforeEnqueue = camera.commands.size
            try {
                gallery.enqueueSelection()
                publishing.await()
                val next = order.subList(35, 45)
                val whilePublishing = camera.commands.size
                gallery.updateViewport(ready.sessionId, next, scrolling = false)
                delay(180)
                assertTrue(camera.commands.drop(whilePublishing).none { it.opcode == INFO || it.opcode == THUMB })

                val batchCommands = camera.commands.drop(beforeEnqueue)
                val originalMode = batchCommands.indexOfFirst { it.opcode == SET_PROP && it.params == listOf(REAL_SIZE) }
                val firstPartial = batchCommands.indexOfFirst { it.opcode == PARTIAL }
                assertTrue(originalMode in 0 until firstPartial)
                assertTrue(batchCommands.subList(originalMode, firstPartial).any { it.opcode == SET_PROP && it.params == listOf(0xD226u) })
                assertTrue(FakeFujiCamera.PropertyWrite(REAL_SIZE, 1u) in camera.propertyWrites)
                assertTrue(FakeFujiCamera.PropertyWrite(0xD226u, 2u) in camera.propertyWrites)
                assertEquals(selection, batchCommands.subList(originalMode, firstPartial - 1).filter { it.opcode == INFO }.map { it.params.single() })
                assertTrue(batchCommands.filter { it.opcode == INFO }.all { it.params.single() in selection })
                assertTrue(batchCommands.none { it.opcode == THUMB })

                finishPublication.complete(Unit)
                assertEquals(2, queue.observeImportedMedia(ready.cameraKey).first { it.size == 2 }.size)
                assertTrue(queue.observeImportedMedia("other camera").first().isEmpty())
                gallery.images.first { it.keys.containsAll(next) }
                assertTrue(camera.commands.drop(whilePublishing).any { it.opcode == THUMB && it.params.single() in next })

                val imported = gallery.state.first { state -> selection.all { state.cell(it)?.imported == true } }
                assertEquals(CATALOG_SIZE, imported.cell(selection.first())?.media?.single()?.info?.size)
                gallery.selectFilter(GalleryFilter.UNIMPORTED)
                val filtered = gallery.state.first { it.filter == GalleryFilter.UNIMPORTED }
                assertTrue(selection.none { filtered.cell(it) != null })
                assertTrue(filtered.cell(next.first())?.imported == false)
            } finally {
                finishPublication.complete(Unit)
            }
        }
    }

    @Test
    fun usbPairsAndFiltersUseExactSizesAndViewerUpgradesBothJpgAndRaf() = scenario {
        val thumb = jpeg(160, 120)
        val fullJpg = jpeg(2560, 1704)
        val original = fullJpg.copyOf(CameraCapabilityProfile.USB_CHUNK_BYTES + 731)
        val raw = FakeFujiCamera.raf(jpeg(4416, 2944))
        val jpgObject = CameraObject("DSCF0001.JPG", original)
        val camera = FakeFujiCamera(
            mapOf(
                5u to jpgObject,
                4u to CameraObject("DSCF0001.RAF", raw, format = 0xB103),
                3u to CameraObject("DSCF0002.MOV", byteArrayOf(0, 0, 0, 8, 102, 116, 121, 112), format = 0x300D),
                2u to jpgObject.copy(bytes = fullJpg, parent = 0x2020u),
                1u to CameraObject("DSCF0003.JPG", thumb, captureDate = "20261207T091200"),
            ), mode = FakeFujiCamera.Mode.USB, nowMs = ::nowMs,
        ).apply { thumbnailJpeg = thumb }
        val ready = connectUsb(camera)
        assertEquals(1, queue.enqueue(ready, listOf(5u)).jobIds.size)
        queue.observeImportedMedia(ready.cameraKey).first { it.size == 1 }
        val gallery = gallery()
        gallery.state.first { it.session == ready }
        gallery.updateViewport(ready.sessionId, connection.handles.value, scrolling = false)
        gallery.images.first { it.size == 5 }
        val all = gallery.state.first { state -> state.days.sumOf { day -> day.cells.sumOf { it.media.size } } == 5 }

        val pair = assertNotNull(all.cell(5u))
        assertEquals("R+J", pair.badge)
        assertEquals(listOf(5u, 4u), pair.handles)
        assertEquals(listOf(true, false), pair.media.map { it.imported })
        assertFalse(assertNotNull(all.cell(2u)).imported) // Same name, storage and timestamp, different length.
        assertEquals(listOf(LocalDate.of(2026, 12, 8), LocalDate.of(2026, 12, 7)), all.days.map { it.date })
        gallery.toggleSelection(pair)
        gallery.state.first { it.selected == pair.handles }
        gallery.clearSelection()
        gallery.selectDay(LocalDate.of(2026, 12, 7))
        gallery.state.first { it.selected == listOf(1u) }
        gallery.clearSelection()

        assertEquals(setOf(5u, 2u, 1u), gallery.filteredHandles(GalleryFilter.JPG))
        assertEquals(setOf(4u), gallery.filteredHandles(GalleryFilter.RAW))
        assertEquals(setOf(3u), gallery.filteredHandles(GalleryFilter.VIDEO))
        assertEquals(setOf(4u, 3u, 2u, 1u), gallery.filteredHandles(GalleryFilter.UNIMPORTED))
        gallery.selectFilter(GalleryFilter.ALL)
        gallery.state.first { it.filter == GalleryFilter.ALL }
        val request = assertNotNull(gallery.openViewer(pair))
        gallery.clearViewport(ready.sessionId)
        val since = camera.commands.size
        val viewer = track(ViewerViewModel(media, request))
        val l1 = viewer.state.first { it.image?.level == PreviewLevel.L1 }
        assertEquals(160 to 120, l1.image!!.bitmap.let { it.width to it.height })
        val l3 = viewer.state.first { it.image?.level == PreviewLevel.L3 }
        assertEquals(2560 to 1704, l3.image!!.bitmap.let { it.width to it.height })
        assertTrue(l3.imported)
        assertNotNull(l3.publishedUri)
        assertEquals(listOf(MediaKind.JPG to true, MediaKind.RAF to false), l3.variants.map { it.kind to it.selected })
        assertEquals(listOf(true, false), l3.variants.map { it.imported })
        val previewCommands = camera.commands.drop(since)
        val chunks = previewCommands.filter { it.opcode == PARTIAL }
        assertEquals(listOf(0u, CameraCapabilityProfile.USB_CHUNK_BYTES.toUInt()), chunks.map { it.params[1] })
        assertTrue(chunks.all { it.params[1] % 512u == 0u })
        assertTrue(previewCommands.none { it.opcode == THUMB }) // L1 was already cached by the grid.
        assertContentEquals(fullJpg, connection.preview(ready, 5u))

        viewer.showPage(l3.variants[1].pageIndex)
        val raf = viewer.state.first { it.info?.handle == 4u && it.image?.level == PreviewLevel.L3 }
        assertEquals(4416 to 2944, raf.image!!.bitmap.let { it.width to it.height })
        assertFalse(raf.imported)
        assertEquals(listOf(MediaKind.JPG to false, MediaKind.RAF to true), raf.variants.map { it.kind to it.selected })

        viewer.enqueuePair()
        val bothImported = viewer.state.first { it.info?.handle == 4u && it.imported && it.publishedUri != null }
        assertTrue(bothImported.variants.all { it.imported })
    }

    @Test
    fun wifiViewerUsesTheDelayedResizedPreviewEvenWithNoRetainedCatalogHandles() = scenario {
        val camera = wifiCard(2).apply { resizedPreviewJpeg = jpeg(3120, 2080) }
        val ready = connectWifi(camera)
        val gallery = gallery()
        gallery.state.first { it.session == ready }
        val handle = connection.handles.value.first()
        gallery.updateViewport(ready.sessionId, listOf(handle), scrolling = false)
        gallery.images.first { handle in it }
        val row = gallery.state.first { it.cell(handle)?.media?.isNotEmpty() == true }
        val request = assertNotNull(gallery.openViewer(assertNotNull(row.cell(handle))))
        gallery.clearViewport(ready.sessionId)
        val since = camera.commands.size
        val startedAt = nowMs()
        val viewer = track(ViewerViewModel(media, request))
        val thumb = viewer.state.first { it.image?.level == PreviewLevel.L1 }.image!!.bitmap
        assertEquals(640 to 480, thumb.width to thumb.height)
        val preview = viewer.state.first { it.image?.level == PreviewLevel.L2 }.image!!.bitmap
        assertEquals(3120 to 2080, preview.width to preview.height)
        val resized = camera.commands.drop(since).first { it.opcode == PARTIAL }
        assertTrue(resized.atMs - startedAt >= ViewerViewModel.HIGH_RES_DELAY_MS)
        assertEquals(handle, resized.params.first())
        assertTrue(camera.propertyWrites.any { it.property == 0xD226u && it.value == 1u })
        assertTrue(camera.propertyWrites.filter { it.property == REAL_SIZE }.all { it.value == 0u })
    }

    @Test
    fun clearingViewportPreservesLoadedThumbnailsMetadataAndScrollPositionWithoutReload() = scenario {
        val camera = wifiCard(40)
        val ready = connectWifi(camera)
        val gallery = gallery()
        gallery.state.first { it.session == ready && it.days.isNotEmpty() }
        val visible = connection.handles.value.take(20)
        val window = connection.handles.value.take(30).toSet()
        gallery.updateViewport(ready.sessionId, visible, scrolling = false)
        gallery.images.first { it.keys == window }
        gallery.saveScrollPosition(ready.sessionId, index = 12, offset = 340)
        val beforeLeave = camera.commands.size

        gallery.clearViewport(ready.sessionId)
        delay(50)
        assertEquals(window, gallery.images.value.keys)
        assertEquals(12 to 340, gallery.scrollPosition(ready.sessionId))

        gallery.updateViewport(ready.sessionId, visible, scrolling = false)
        delay(GalleryViewModel.SCROLL_SETTLE_MS + 80)
        assertEquals(window, gallery.images.value.keys)
        assertTrue(camera.commands.drop(beforeLeave).none { it.opcode == INFO || it.opcode == THUMB })

        connection.disconnect()
        val next = connectWifi(wifiCard(5))
        gallery.state.first { it.session == next }
        assertEquals(0 to 0, gallery.scrollPosition(next.sessionId))
        assertTrue(gallery.images.value.isEmpty())
    }

    @Test
    fun transfersViewModelTracksConnectionStateAllowsDisconnectAndHidesStalePreparingErrors() = scenario {
        val camera = FakeFujiCamera(mapOf(1u to CameraObject("DSCF0001.JPG", jpeg(1200, 800))), mode = FakeFujiCamera.Mode.USB)
        val transfers = track(TransfersViewModel(queue, connection))
        assertFalse(transfers.state.value.connected)
        val ready = connectUsb(camera)
        transfers.state.first { it.connected }
        assertEquals(ready, connection.state.value)
        transfers.disconnect()
        transfers.state.first { !it.connected }
        assertTrue(transfers.state.value.groups[TransferGroup.FAILED].isNullOrEmpty())
    }

    @Test
    fun transfersOrdersNewestDownloadsFirstAndFormatsTimestamps() = scenario {
        val camera = FakeFujiCamera(
            files = mapOf(
                1u to CameraObject("DSCF0001.JPG", jpeg(640, 480)),
                2u to CameraObject("DSCF0002.JPG", jpeg(640, 480)),
            ),
            mode = FakeFujiCamera.Mode.USB,
        )
        val transfers = track(TransfersViewModel(queue, connection))
        val ready = connectUsb(camera)

        queue.enqueue(ready, listOf(1u))
        transfers.state.first { it.groups[TransferGroup.COMPLETED]?.size == 1 }
        delay(10)
        queue.enqueue(ready, listOf(2u))
        val done = transfers.state.first { it.groups[TransferGroup.COMPLETED]?.size == 2 }
        val completed = done.groups.getValue(TransferGroup.COMPLETED)
        assertEquals(listOf("DSCF0002.JPG", "DSCF0001.JPG"), completed.map { it.filename })
        assertTrue(completed[0].updatedAt >= completed[1].updatedAt)
        val ts = Instant.parse("2026-12-08T14:57:35Z").toEpochMilli()
        assertEquals("12-08 22:57:35", formatTransferTimestamp(ts, ZoneOffset.ofHours(8)))
    }

    @Test
    fun videoWithoutCameraThumbnailOpensAndDownloadsWithoutRefusalError() = scenario {
        val mov = byteArrayOf(0, 0, 0, 0x18) + "ftypqt  ".toByteArray() + ByteArray(600) { 0x33 }
        val camera = FakeFujiCamera(
            files = mapOf(1u to CameraObject("DSCF0852.MOV", mov, format = 0x300D)),
            mode = FakeFujiCamera.Mode.USB,
        ).apply {
            scriptedReplies[FakeFujiCamera.CommandKey(THUMB)] = ArrayDeque(listOf(0x2009, 0x2009))
        }
        val gallery = gallery()
        val ready = connectUsb(camera)
        gallery.state.first { it.session == ready }
        gallery.updateViewport(ready.sessionId, listOf(1u), scrolling = false)
        val populated = gallery.state.first { it.cell(1u)?.media?.isNotEmpty() == true }
        delay(GalleryViewModel.SCROLL_SETTLE_MS + 80)
        val afterThumbAttempt = gallery.state.first { it.cell(1u) != null }
        val cell = assertNotNull(afterThumbAttempt.cell(1u) ?: populated.cell(1u))
        assertFalse(cell.failed)

        val request = assertNotNull(gallery.openViewer(cell))
        val viewer = track(ViewerViewModel(media, request))
        val settled = viewer.state.first { !it.loading }
        assertNull(settled.error)
        assertNull(settled.image)
        assertTrue(settled.canDownload)

        viewer.enqueueCurrent()
        val imported = viewer.state.first { it.imported && it.publishedUri != null }
        assertEquals("content://fixture/DSCF0852.MOV", imported.publishedUri)
    }

    private fun scenario(
        publisher: MediaPublisher = MediaPublisher { _, name, _, _ -> "content://fixture/$name" },
        block: suspend Rig.() -> Unit,
    ) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                runBlocking(main) {
                    val context = RuntimeEnvironment.getApplication()
                    val database = Room.inMemoryDatabaseBuilder(context, FujiLinkDatabase::class.java).build()
                    val owner = SupervisorJob(coroutineContext[Job])
                    val rig = Rig(CoroutineScope(coroutineContext + owner), database, temporary.newFolder(), publisher)
                    try {
                        withTimeout(20_000) { rig.block() }
                    } finally {
                        rig.close()
                        owner.cancelAndJoin()
                        database.close()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    private class Rig(scope: CoroutineScope, database: FujiLinkDatabase, dir: File, publisher: MediaPublisher) {
        val connection = ConnectionCoordinator(scope)
        val queue = TransferQueueManager(scope, database, connection, dir, publisher)
        val media = CameraMedia(connection, queue, ThumbnailCacheManager(RuntimeEnvironment.getApplication()))
        private val models = mutableListOf<ViewModel>()

        fun gallery() = track(GalleryViewModel(media))
        fun <T : ViewModel> track(model: T): T = model.also { models += it }

        suspend fun connectWifi(camera: FakeFujiCamera, transport: PtpByteTransport = camera.connect()): ConnectionState.Ready {
            connection.connectWifi("wifi-camera") { report ->
                FujiWifiLink(
                    openBle = {
                        report(ConnectionState.BleConnecting)
                        FujiBleWorkflow(FakeGattTransport())
                    },
                    associate = {
                        report(ConnectionState.WifiJoining)
                        object : AssociatedCameraNetwork {
                            override suspend fun openSocket(request: WifiSocketRequest) = transport
                            override fun close() = Unit
                        }
                    },
                )
            }
            return ready()
        }

        suspend fun connectUsb(camera: FakeFujiCamera): ConnectionState.Ready {
            connection.connectUsb("usb-camera", openTransport = camera::connect)
            return ready()
        }

        private suspend fun ready() = connection.state.filterIsInstance<ConnectionState.Ready>().first()

        suspend fun close() {
            models.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() }
            connection.disconnect()
        }
    }

    private suspend fun GalleryViewModel.filteredHandles(filter: GalleryFilter): Set<UInt> {
        selectFilter(filter)
        return state.first { it.filter == filter }.days.flatMap { it.cells }.flatMap { it.handles }.toSet()
    }

    private fun GalleryUiState.cell(handle: UInt): GalleryCell? =
        days.asSequence().flatMap { it.cells.asSequence() }.firstOrNull { handle in it.handles }

    private fun FakeFujiCamera.catalogCommands() = commands.filter { it.opcode == INFO || it.opcode == THUMB }

    private fun wifiCard(count: Int): FakeFujiCamera {
        val original = jpeg(1200, 800)
        val files = (1..count).associate { it.toUInt() to CameraObject("DSCF%04d.JPG".format(it), original) }
        return FakeFujiCamera(files, faults = setOf(FakeFujiCamera.Fault.CATALOG_PREVIEW_SIZE), nowMs = ::nowMs).apply {
            thumbnailJpeg = jpeg(640, 480)
        }
    }

    private fun jpeg(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val INFO = 0x1008
        private const val THUMB = 0x100A
        private const val GET_PROP = 0x1015
        private const val SET_PROP = 0x1016
        private const val PARTIAL = 0x101B
        private const val REAL_SIZE = 0xD227u
        private const val OBJECT_HANDLES = 0xD621u
        private const val CATALOG_SIZE = 167_936L
        private fun nowMs() = System.nanoTime() / 1_000_000L
    }
}
