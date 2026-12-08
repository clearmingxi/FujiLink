package com.fujilink.core.protocol

import com.fujilink.core.protocol.FakeFujiCamera.CameraObject
import com.fujilink.core.protocol.FakeFujiCamera.CommandKey
import com.fujilink.core.protocol.FakeFujiCamera.Companion.HANDLE
import com.fujilink.core.protocol.FakeFujiCamera.Companion.jpeg
import com.fujilink.core.protocol.FakeFujiCamera.Fault
import com.fujilink.core.protocol.FakeFujiCamera.PropertyWrite
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.FujiWifiSession
import com.fujilink.core.protocol.ptp.Op
import com.fujilink.core.protocol.ptp.PTP_BUSY
import com.fujilink.core.protocol.ptp.PTP_GENERAL_ERROR
import com.fujilink.core.protocol.ptp.PTP_STORE_NOT_AVAILABLE
import com.fujilink.core.protocol.ptp.Prop
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.u16
import com.fujilink.core.protocol.ptp.useSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WifiSessionStateTests {
    @Test
    fun allGalleryReadinessCommandsRetryTransientResponses() = runTest {
        val camera = FakeFujiCamera(faults = setOf(Fault.GALLERY_BUSY), nowMs = { currentTime })
        val conditions = mapOf(
            CommandKey(0x9054) to listOf(PTP_BUSY, PTP_STORE_NOT_AVAILABLE, PTP_GENERAL_ERROR),
            CommandKey(0x9055) to listOf(PTP_GENERAL_ERROR),
            CommandKey(0x9050) to List(31) { listOf(PTP_BUSY, PTP_STORE_NOT_AVAILABLE, PTP_GENERAL_ERROR)[it % 3] },
            CommandKey(0x9053) to listOf(PTP_STORE_NOT_AVAILABLE, PTP_GENERAL_ERROR, PTP_BUSY),
            CommandKey(Op.GET_PROP, Prop.OBJECT_COUNT) to listOf(PTP_GENERAL_ERROR, PTP_BUSY, PTP_STORE_NOT_AVAILABLE),
            CommandKey(Op.GET_PROP, Prop.OBJECT_HANDLES) to listOf(PTP_STORE_NOT_AVAILABLE, PTP_BUSY, PTP_GENERAL_ERROR),
        )
        conditions.forEach { (key, codes) -> camera.scriptedReplies[key] = ArrayDeque(codes) }
        session(camera).useSession { assertEquals(listOf(HANDLE), it) }
        for ((key, codes) in conditions) {
            val retries = camera.commands.filter {
                it.opcode == key.opcode && (key.property == null || it.params.single() == key.property)
            }
            assertEquals(codes.size + 1, retries.size, key.toString())
            assertTrue(retries.zipWithNext().all { (earlier, later) -> later.atMs - earlier.atMs == 250L })
        }
        assertTrue(Fault.GALLERY_BUSY in camera.observedFaults)
        assertTrue(camera.commands.zipWithNext().all { (earlier, later) -> later.tid == earlier.tid + 1u })
    }

    @Test
    fun extensionInfoIsReprobedAfterSearchAndBusyDf28UsesAFreshRead() = runTest {
        val camera = FakeFujiCamera(faults = setOf(Fault.GALLERY_BUSY)).apply {
            scriptedReplies[CommandKey(0x9054)] = ArrayDeque(listOf(0x2009))
            scriptedReplies[CommandKey(Op.SET_PROP, Prop.VIEW_VERSION)] = ArrayDeque(listOf(PTP_BUSY))
        }
        session(camera).useSession { assertEquals(listOf(HANDLE), it) }
        assertEquals(listOf(0x9054, 0x9055, 0x9050, 0x9054, 0x9055), camera.commands.map { it.opcode }
            .filter { it in setOf(0x9054, 0x9055, 0x9050) })
        assertEquals(listOf(Op.GET_PROP, Op.SET_PROP, Op.GET_PROP, Op.SET_PROP), camera.commands
            .filter { it.params == listOf(Prop.VIEW_VERSION) }.map { it.opcode })
        assertEquals(listOf(PropertyWrite(Prop.VIEW_VERSION, 3u)), camera.propertyWrites.filter {
            it.property == Prop.VIEW_VERSION
        })
    }

    @Test
    fun emptyCatalogNeverRequestsStandardHandles() = runTest {
        for (emptyData in listOf(false, true)) {
            val camera = FakeFujiCamera(files = emptyMap()).apply { countZeroWithoutHandleDataset = emptyData }
            session(camera).useSession { handles ->
                assertEquals(emptyList(), handles)
                assertEquals(emptyList(), refreshCatalog())
            }
            assertTrue(camera.commands.none { it.opcode == Op.HANDLES })
            assertEquals(1, camera.closeWriteAttempts)
        }
    }

    @Test
    fun unavailableCatalogStopsAtThePollingDeadlineAndCloses() = runTest {
        val camera = FakeFujiCamera(faults = setOf(Fault.CATALOG_UNAVAILABLE), nowMs = { currentTime })
        val failure = assertFailsWith<ProtocolFailure> { session(camera).useSession { error("no catalog expected") } }
        assertEquals(FailureReason.PTP_REFUSED, failure.reason)
        assertEquals(PTP_GENERAL_ERROR, failure.ptpCode)
        for (property in listOf(Prop.OBJECT_COUNT, Prop.OBJECT_HANDLES)) {
            val times = camera.commands.filter { it.opcode == Op.GET_PROP && it.params == listOf(property) }
                .map { it.atMs }
            assertEquals((0L..1_250L step 250).toList(), times.map { it - times.first() })
        }
        assertTrue(Fault.CATALOG_UNAVAILABLE in camera.observedFaults)
        assertTrue(camera.commands.none { it.opcode == Op.HANDLES })
        assertEquals(Op.CLOSE, camera.commands.last().opcode)
        assertTrue(camera.closed)
    }

    @Test
    fun catalogStaysInPreviewSizeModeAndOnlySelectedHandlesRefreshOriginalSize() = runTest {
        val original = jpeg(12_000)
        val selected = CameraObject("DSCF0001.JPG", original)
        val otherHandle = HANDLE + 1u
        val camera = FakeFujiCamera(
            files = mapOf(otherHandle to selected.copy(name = "DSCF0002.JPG"), HANDLE to selected),
            faults = setOf(Fault.CATALOG_PREVIEW_SIZE),
        )
        session(camera).useSession { handles ->
            assertEquals(listOf(HANDLE, otherHandle), handles)
            assertEquals(167_936L, describe(HANDLE).size)
            val mark = camera.commands.size
            val refreshed = startOriginalReads(listOf(HANDLE, HANDLE))
            assertEquals(listOf(HANDLE), refreshed.keys.toList())
            assertEquals(original.size.toLong(), refreshed.getValue(HANDLE).size)
            assertEquals(listOf(Prop.REAL_SIZE, Prop.COMPRESSION), camera.commands.drop(mark).take(2)
                .map { it.params.single() })
            assertEquals(listOf(listOf(HANDLE)), camera.commands.drop(mark).filter { it.opcode == Op.INFO }
                .map { it.params })
            assertEquals(167_936L, describe(otherHandle).size)
            val rejected = assertFailsWith<ProtocolFailure> { readPartial(otherHandle, 0, 512) }
            assertEquals(FailureReason.ORIGINAL_READ_NOT_PREPARED, rejected.reason)
            assertContentEquals(original.copyOfRange(0, 512), readPartial(HANDLE, 0, 512).bytes)
        }
        assertTrue(Fault.CATALOG_PREVIEW_SIZE in camera.observedFaults)
        assertEquals(listOf(0u, 1u, 0u, 1u, 0u), camera.propertyWrites.filter { it.property == Prop.REAL_SIZE }
            .map { it.value })
    }

    @Test
    fun standardAndLegacyObjectInfoPreserveDatesStorageAndParent() = runTest {
        val name = "雪山.JPG"
        for (legacy in listOf(false, true)) {
            val expected = CameraObject(name, jpeg(2_048), captureDate = if (legacy) "" else "20261208T120000.0+0800")
            val camera = FakeFujiCamera(files = mapOf(HANDLE to expected)).apply { useLegacySizeLayout = legacy }
            session(camera).useSession {
                val info = describe(HANDLE)
                assertEquals(HANDLE, info.handle)
                assertEquals(name, info.filename)
                assertEquals(expected.bytes.size.toLong(), info.size)
                assertEquals(expected.captureDate, info.captureDate)
                assertEquals(expected.storageId, info.storageId)
                assertEquals(expected.parent, info.parentObject)
            }
        }
    }

    @Test
    fun cursorResetsBeforeThumbnailAndEveryNonsequentialPartial() = runTest {
        val otherHandle = HANDLE + 1u
        val obj = CameraObject("DSCF0001.JPG", jpeg(8192))
        val camera = FakeFujiCamera(files = mapOf(HANDLE to obj, otherHandle to obj.copy(name = "DSCF0002.JPG")))
        session(camera).useSession {
            assertContentEquals(jpeg(), thumbnail(HANDLE))
            assertEquals(listOf(Op.INFO, Op.THUMB), camera.commands.takeLast(2).map { it.opcode })
            startOriginalReads(listOf(HANDLE, otherHandle))
            val mark = camera.commands.size
            readPartial(HANDLE, 512, 512)
            readPartial(HANDLE, 1024, 512)
            readPartial(HANDLE, 4096, 512)
            readPartial(otherHandle, 4608, 512)
            assertEquals(
                listOf(Op.INFO, Op.PARTIAL, Op.PARTIAL, Op.INFO, Op.PARTIAL, Op.INFO, Op.PARTIAL),
                camera.commands.drop(mark).map { it.opcode },
            )
            camera.partialReadDelayMs = 20
            coroutineScope {
                val partial = async { readPartial(HANDLE, 0, 512) }
                runCurrent()
                val thumb = async { thumbnail(otherHandle) }
                assertContentEquals(jpeg(), thumb.await())
                assertEquals(512, partial.await().bytes.size)
            }
            assertTrue(camera.commands.zipWithNext().all { (earlier, later) -> later.tid == earlier.tid + 1u })
        }
    }

    @Test
    fun coldRebootPrimesZeroWithExactly512BytesAndRetriesTheOriginalOffset() = runTest {
        val original = jpeg(8_192)
        val camera = FakeFujiCamera(mapOf(HANDLE to CameraObject("DSCF0001.JPG", original)), faults = setOf(Fault.COLD_REBOOT))
        session(camera).useSession {
            startOriginalReads(listOf(HANDLE))
            val mark = camera.commands.size
            assertContentEquals(original.copyOfRange(1024, 1536), readPartial(HANDLE, 1024, 512).bytes)
            val wire = camera.commands.drop(mark)
            assertEquals(listOf(Op.INFO, Op.PARTIAL, Op.INFO, Op.PARTIAL, Op.INFO, Op.PARTIAL), wire.map { it.opcode })
            assertEquals(listOf(1024u, 0u, 1024u), wire.filter { it.opcode == Op.PARTIAL }.map { it.params[1] })
            assertTrue(wire.filter { it.opcode == Op.PARTIAL }.all { it.params[2] == 512u })
        }
        assertTrue(Fault.COLD_REBOOT in camera.observedFaults)
    }

    @Test
    fun resizedPreviewReadsSequentiallyAndRestoresBrowseMode() = runTest {
        val camera = FakeFujiCamera()
        session(camera).useSession {
            assertContentEquals(jpeg(2 * 1024 * 1024 + 999), resizedPreview(HANDLE, resizeRate = 1))
            assertEquals(listOf(0u, 1_048_576u, 2_097_152u), camera.commands.filter { it.opcode == Op.PARTIAL }
                .map { it.params[1] })
            assertEquals(listOf(0u, 1u, 0u), camera.propertyWrites.filter { it.property == Prop.COMPRESSION }
                .map { it.value })
            assertContentEquals(jpeg(), thumbnail(HANDLE))
        }
    }

    @Test
    fun idleHeartbeatsStartAtTenSecondsAndRespectForegroundActivity() = runTest {
        val camera = FakeFujiCamera(nowMs = { currentTime })
        fun eventPolls() = camera.commands.count { it.opcode == Op.GET_PROP && it.params == listOf(Prop.EVENTS) }
        session(camera).useSession {
            val initial = eventPolls()
            advanceTimeBy(9_000)
            assertFalse(keepAliveIfIdle())
            describe(HANDLE)
            advanceTimeBy(9_999)
            runCurrent()
            assertEquals(initial, eventPolls())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(initial + 1, eventPolls())
            assertEquals(6u, keepAliveD212().getValue(Prop.CAMERA_STATE))
            assertEquals(initial + 2, eventPolls())
            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(initial + 3, eventPolls())
        }
    }

    @Test
    fun shortOrMalformedEventListNeverBreaksTheHeartbeat() = runTest {
        // Captured from X-T30 III fw 1.10 on OnePlus 12: count=1 but only five bytes follow.
        val observed = "01002fd2010000".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val camera = FakeFujiCamera()
        session(camera).useSession {
            for (payload in listOf(
                observed, byteArrayOf(), byteArrayOf(0), byteArrayOf(3, 0, 0, 0xDF.toByte()),
                byteArrayOf(0, 0, 9, 9, 9),
            )) {
                camera.eventsPayload = payload
                assertTrue(keepAliveD212().isEmpty(), payload.joinToString { "%02x".format(it) })
                assertContentEquals(jpeg(), thumbnail(HANDLE))
            }
            // Complete leading entries still decode when a trailing entry is cut short.
            camera.eventsPayload = byteArrayOf(2, 0, 0, 0xDF.toByte(), 6, 0, 0, 0, 0x2F, 0xD2.toByte(), 1)
            assertEquals(mapOf(0xDF00 to 6u), keepAliveD212())
            assertContentEquals(jpeg(), thumbnail(HANDLE))
        }
    }

    @Test
    fun initUsesAtMostThreeSocketsAndReleasesEveryFailedSocket() = runTest {
        val first = FakeFujiCamera(faults = setOf(Fault.INIT_TIMEOUT))
        val second = FakeFujiCamera(faults = setOf(Fault.INVALID_INIT_ACK))
        val third = FakeFujiCamera()
        val remaining = ArrayDeque(listOf(second, third))
        session(first) { remaining.removeFirst().connect() }.useSession { assertEquals(listOf(HANDLE), it) }
        assertTrue(remaining.isEmpty())
        assertTrue(Fault.INIT_TIMEOUT in first.observedFaults)
        assertTrue(Fault.INVALID_INIT_ACK in second.observedFaults)
        assertTrue(listOf(first, second, third).all { it.closed })
        assertEquals(1, third.goodbyes)

        val broken = List(3) { FakeFujiCamera(faults = setOf(Fault.INVALID_INIT_ACK)) }
        var next = 1
        val failure = assertFailsWith<ProtocolFailure> {
            session(broken.first()) { broken[next++].connect() }.useSession { error("no session expected") }
        }
        assertEquals(FailureReason.BAD_PACKET, failure.reason)
        assertEquals(3, next)
        assertTrue(broken.all { it.closed })
    }

    @Test
    fun postInitTcpDropOnlyAttemptsCloseAndDoesNotReopenTheSocket() = runTest {
        val jpg = jpeg(2048)
        val camera = FakeFujiCamera(mapOf(HANDLE to CameraObject("DSCF0001.JPG", jpg)), faults = setOf(Fault.TCP_DROP))
        val failure = assertFailsWith<ProtocolFailure> {
            session(camera) { error("socket retries must stop after Init") }.useSession {
                startOriginalReads(listOf(HANDLE))
                readPartial(HANDLE, 512, 512)
            }
        }
        assertEquals(FailureReason.TCP_DISCONNECTED, failure.reason)
        assertTrue(Fault.TCP_DROP in camera.observedFaults)
        assertEquals(1, camera.closeWriteAttempts)
        assertTrue(camera.closed)
    }

    @Test
    fun waitingHeartbeatPreservesTheForegroundDisconnectReason() = runTest {
        val camera = FakeFujiCamera(faults = setOf(Fault.TCP_DROP))
        val delegate = camera.connect()
        val transport = object : PtpByteTransport by delegate {
            override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
                if (bytes.size >= 12 && bytes.u16(6) == Op.PARTIAL) delay(10_001)
                delegate.writeAll(bytes, timeoutMs)
            }
        }
        val failure = assertFailsWith<ProtocolFailure> {
            FujiWifiSession(transport, clock = testScheduler.timeSource).useSession {
                startOriginalReads(it)
                readPartial(it.single(), 512, 512)
            }
        }
        assertEquals(FailureReason.TCP_DISCONNECTED, failure.reason)
        assertEquals(1, camera.closeWriteAttempts)
    }

    @Test
    fun wifiSetupCancellationAndRestoreFailureBothCloseTheOpenedSession() = runTest {
        val pendingApproval = FakeFujiCamera().apply { approved = false }
        val job = launch { session(pendingApproval).useSession { error("no approval expected") } }
        advanceTimeBy(50)
        runCurrent()
        assertTrue(pendingApproval.commands.any { it.opcode == Op.OPEN })
        job.cancelAndJoin()
        assertEquals(Op.CLOSE, pendingApproval.commands.last().opcode)
        assertTrue(pendingApproval.closed)

        val restore = FakeFujiCamera()
        val failure = assertFailsWith<ProtocolFailure> {
            session(restore).useSession {
                startOriginalReads(listOf(HANDLE))
                restore.failSetOn = PropertyWrite(Prop.COMPRESSION, 0u)
            }
        }
        assertEquals(PTP_GENERAL_ERROR, failure.ptpCode)
        assertEquals(Op.CLOSE, restore.commands.last().opcode)
        assertTrue(restore.propertyWrites.contains(PropertyWrite(Prop.REAL_SIZE, 0u)))
        assertTrue(restore.closed)
    }

    private fun TestScope.session(camera: FakeFujiCamera, reopen: (suspend () -> PtpByteTransport)? = null): FujiWifiSession =
        FujiWifiSession(camera.connect(), clock = testScheduler.timeSource, reopenTransport = reopen)
}
