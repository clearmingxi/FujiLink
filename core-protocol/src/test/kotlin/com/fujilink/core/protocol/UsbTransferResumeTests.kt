package com.fujilink.core.protocol

import com.fujilink.core.protocol.FakeFujiCamera.CameraObject
import com.fujilink.core.protocol.FakeFujiCamera.Companion.HANDLE
import com.fujilink.core.protocol.FakeFujiCamera.Companion.jpeg
import com.fujilink.core.protocol.FakeFujiCamera.Companion.raf
import com.fujilink.core.protocol.FakeFujiCamera.Fault
import com.fujilink.core.protocol.FakeFujiCamera.Mode
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.profile.CameraCapabilityProfile.Companion.USB_CHUNK_BYTES
import com.fujilink.core.protocol.profile.WifiObjectSizeLayout
import com.fujilink.core.protocol.ptp.FujiUsbSession
import com.fujilink.core.protocol.ptp.FujiWifiSession
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.Op
import com.fujilink.core.protocol.ptp.PTP_INVALID_PARAMETER
import com.fujilink.core.protocol.ptp.PtpChannel
import com.fujilink.core.protocol.ptp.useSession
import com.fujilink.core.protocol.transfer.MediaValidation
import com.fujilink.core.protocol.transfer.PartFileTransfer
import com.fujilink.core.protocol.transfer.TransferProgress
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.time.TimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UsbTransferResumeTests {
    @Test
    fun usbRafPreviewReadsFromZeroAndRoundsItsEndToTheNextBoundary() = runTest {
        val jpeg = jpeg(USB_CHUNK_BYTES + 789)
        val camera = usb(CameraObject("DSCF0001.RAF", raf(jpeg), format = 0xb103), Fault.USB_UNALIGNED_OFFSET)
        FujiUsbSession(camera.connect()).useSession {
            val info = describe(it.single())
            assertContentEquals(jpeg, rafPreview(info))
            val partials = camera.commands.filter { it.opcode == Op.PARTIAL }.map { it.params }
            assertEquals(listOf(0u, 512u, (USB_CHUNK_BYTES + 512).toUInt()), partials.map { it[1] })
            assertEquals(listOf(512u, USB_CHUNK_BYTES.toUInt(), 512u), partials.map { it[2] })
            assertFalse(Fault.USB_UNALIGNED_OFFSET in camera.observedFaults)
        }
        assertEquals(1, camera.closeWriteAttempts)
    }

    @Test
    fun misalignedUsbOffsetsAreBlockedBeforeTheWireAndTheFakeModelsTheFirmwareRefusal() = runTest {
        val camera = usb(CameraObject("DSCF0001.RAF", raf(jpeg(700)), format = 0xb103), Fault.USB_UNALIGNED_OFFSET)
        FujiUsbSession(camera.connect()).useSession {
            val failure = assertFailsWith<ProtocolFailure> { readPartial(it.single(), 148, 512) }
            assertEquals(FailureReason.USB_UNALIGNED_OFFSET, failure.reason)
            assertTrue(camera.commands.none { it.opcode == Op.PARTIAL })
        }

        val rawFake = usb(CameraObject("DSCF0001.RAF", raf(jpeg(700)), format = 0xb103), Fault.USB_UNALIGNED_OFFSET)
        rawFake.connect().use { transport ->
            val channel = PtpChannel(transport, 0u, TimeSource.Monotonic, wifi = false)
            channel.transact(Op.OPEN, listOf(1u)).checked()
            assertEquals(PTP_INVALID_PARAMETER, channel.transact(Op.PARTIAL, listOf(HANDLE, 148u, 512u)).code)
            channel.transact(Op.CLOSE).checked()
        }
        assertTrue(Fault.USB_UNALIGNED_OFFSET in rawFake.observedFaults)
    }

    @Test
    fun malformedRafRangesAreRejectedAfterOnlyTheHeader() = runTest {
        val camera = usb(CameraObject("DSCF0001.RAF", raf(jpeg(700)), format = 0xb103), Fault.INVALID_RAF_RANGE)
        val failure = assertFailsWith<ProtocolFailure> {
            FujiUsbSession(camera.connect()).useSession { rafPreview(describe(it.single())) }
        }
        assertEquals(FailureReason.BAD_MEDIA, failure.reason)
        assertEquals(listOf(listOf(HANDLE, 0u, 512u)), camera.commands.filter { it.opcode == Op.PARTIAL }.map { it.params })
        assertTrue(Fault.INVALID_RAF_RANGE in camera.observedFaults)
        assertTrue(camera.closed)
    }

    @Test
    fun usbJpegPreviewRejectsOversizedAndTruncatedImages() = runTest {
        val truncated = jpeg(1_024).dropLast(2).toByteArray()
        val camera = usb(CameraObject("DSCF0001.JPG", truncated))
        FujiUsbSession(camera.connect()).useSession { handles ->
            val info = describe(handles.single())
            val oversized = info.copy(size = FujiUsbSession.MAX_JPEG_PREVIEW_BYTES + 1L)
            assertEquals(FailureReason.PREVIEW_TOO_LARGE, assertFailsWith<ProtocolFailure> { jpegPreview(oversized) }.reason)
            assertTrue(camera.commands.none { it.opcode == Op.PARTIAL })
            assertEquals(FailureReason.BAD_MEDIA, assertFailsWith<ProtocolFailure> { jpegPreview(info) }.reason)
        }
        assertEquals(Op.CLOSE, camera.commands.last().opcode)
    }

    @Test
    fun bulkReadKeepsBufferedBytesAndToleratesZeroLengthPackets() = runTest {
        val original = jpeg(100_000)
        val camera = usb(CameraObject("DSCF0001.JPG", original), Fault.USB_ZERO_LENGTH_PACKET)
        FujiUsbSession(camera.connect()).useSession {
            val chunk = readPartial(it.single(), 0, original.size)
            assertContentEquals(original, chunk.bytes)
            assertTrue(chunk.timing.receives > 1)
        }
        assertEquals(3, camera.zlpCount)
        assertEquals(setOf(16 * 1024), camera.bulkBufferSizes)
        assertTrue(Fault.USB_ZERO_LENGTH_PACKET in camera.observedFaults)
        assertEquals(Op.CLOSE, camera.commands.last().opcode)
    }

    @Test
    fun usbOriginalMovieCrossesTwelveMiBWithFourMiBChunksAndMatchesTheReferenceDigest() = runTest {
        val bytes = ByteArray(12 * 1024 * 1024 + 919) { (it % 251).toByte() }
        "ftyp".toByteArray().copyInto(bytes, 4)
        val camera = usb(CameraObject("DSCF0001.MOV", bytes, format = 0x300d))
        val hash = bytes.inputStream().use { MediaValidation.sha256(it) }
        withPart { part ->
            FujiUsbSession(camera.connect()).useSession {
                val obj = describe(it.single())
                assertEquals(MediaKind.MOV, obj.kind)
                val result = PartFileTransfer().receive(part, MediaKind.MOV, obj.size, USB_CHUNK_BYTES, hash) { offset, length ->
                    readPartial(obj.handle, offset, length)
                }
                assertEquals(bytes.size.toLong(), result.length)
                assertEquals(hash, result.sha256)
                assertEquals(0L, result.resumeOffset)
            }
        }
        val parts = camera.commands.filter { it.opcode == Op.PARTIAL }
        assertEquals(listOf(0, USB_CHUNK_BYTES, 2 * USB_CHUNK_BYTES, 3 * USB_CHUNK_BYTES).map { it.toUInt() },
            parts.map { it.params[1] })
        assertEquals(listOf(USB_CHUNK_BYTES, USB_CHUNK_BYTES, USB_CHUNK_BYTES, 919).map { it.toUInt() },
            parts.map { it.params[2] })
    }

    @Test
    fun partialWriteRollsBackAndNewSessionResumesFromTheAlignedVerifiedPrefix() = runTest {
        val bytes = jpeg(8_192)
        val obj = CameraObject("DSCF0001.JPG", bytes)
        val expected = bytes.inputStream().use { MediaValidation.sha256(it) }
        withPart { part ->
            part.writeBytes(bytes.copyOf(700))
            val first = usb(obj)
            val diskFault = PartFileTransfer { file, block ->
                file.write(block, 0, 17)
                throw IOException("synthetic short write")
            }
            val failure = assertFailsWith<ProtocolFailure> {
                FujiUsbSession(first.connect()).useSession {
                    diskFault.receive(part, MediaKind.JPG, bytes.size.toLong(), 1024, expected) { offset, count ->
                        readPartial(it.single(), offset, count)
                    }
                }
            }
            assertEquals(FailureReason.STORAGE_IO, failure.reason)
            assertEquals(512L, part.length())
            assertContentEquals(bytes.copyOf(512), part.readBytes())
            assertEquals(Op.CLOSE, first.commands.last().opcode)

            val second = usb(obj)
            val progress = mutableListOf<TransferProgress>()
            FujiUsbSession(second.connect()).useSession {
                val done = PartFileTransfer().receive(
                    part, MediaKind.JPG, bytes.size.toLong(), 1024, onProgress = { update -> progress += update },
                ) { offset, count -> readPartial(it.single(), offset, count) }
                assertEquals(512L, done.resumeOffset)
                assertEquals(expected, done.sha256)
                assertContentEquals(bytes, done.file.readBytes())
            }
            assertTrue(second.commands.filter { it.opcode == Op.PARTIAL }.all { it.params[1] % 512u == 0u })
            assertEquals(512L, progress.first().bytesCommitted)
            assertEquals(bytes.size.toLong(), progress.last().bytesCommitted)
            assertTrue(progress.drop(1).all { it.bytesPerSecond > 0 })
        }
    }

    @Test
    fun shortReadLeavesOnlyTheLastCommittedBlockAndAllowsAByteExactResume() = runTest {
        val bytes = jpeg(6_000)
        val objectData = CameraObject("DSCF0001.JPG", bytes)
        val camera = usb(objectData, Fault.SHORT_PARTIAL)
        withPart { part ->
            part.writeBytes(bytes.copyOf(1024))
            val error = assertFailsWith<ProtocolFailure> {
                FujiUsbSession(camera.connect()).useSession {
                    PartFileTransfer().receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { offset, count ->
                        readPartial(it.single(), offset, count)
                    }
                }
            }
            assertEquals(FailureReason.SHORT_READ, error.reason)
            assertContentEquals(bytes.copyOf(1024), part.readBytes())
            assertTrue(Fault.SHORT_PARTIAL in camera.observedFaults)
            assertEquals(Op.CLOSE, camera.commands.last().opcode)

            val fresh = usb(objectData)
            FujiUsbSession(fresh.connect()).useSession {
                val verified = PartFileTransfer().receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { offset, count ->
                    readPartial(it.single(), offset, count)
                }
                assertEquals(1024L, verified.resumeOffset)
                assertContentEquals(bytes, part.readBytes())
            }
        }
    }

    @Test
    fun wifiDropThenCameraColdBootResumesTheSamePartWithoutACorruptTail() = runTest {
        val bytes = jpeg(5_000)
        val data = CameraObject("DSCF0001.JPG", bytes)
        val first = FakeFujiCamera(mapOf(HANDLE to data), faults = setOf(Fault.TCP_DROP)).apply { dropAtOffset = 1024 }
        val rebooted = FakeFujiCamera(mapOf(HANDLE to data), faults = setOf(Fault.COLD_REBOOT))
        withPart { part ->
            val transfer = PartFileTransfer()
            val failed = assertFailsWith<ProtocolFailure> {
                FujiWifiSession(first.connect(), clock = testScheduler.timeSource).useSession {
                    startOriginalReads(it)
                    transfer.receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { offset, count ->
                        readPartial(HANDLE, offset, count)
                    }
                }
            }
            assertEquals(FailureReason.TCP_DISCONNECTED, failed.reason)
            assertContentEquals(bytes.copyOf(1024), part.readBytes())

            val hash = bytes.inputStream().use { MediaValidation.sha256(it) }
            FujiWifiSession(rebooted.connect(), clock = testScheduler.timeSource).useSession {
                startOriginalReads(it)
                val resumed = transfer.receive(part, MediaKind.JPG, bytes.size.toLong(), 1024, hash) { offset, count ->
                    readPartial(HANDLE, offset, count)
                }
                assertEquals(1024L, resumed.resumeOffset)
                assertEquals(hash, resumed.sha256)
                assertContentEquals(bytes, part.readBytes())
            }
        }
        assertTrue(Fault.TCP_DROP in first.observedFaults)
        assertTrue(Fault.COLD_REBOOT in rebooted.observedFaults)
    }

    @Test
    fun availableSpaceAndInvalidHashProduceStructuredStorageFailures() = runTest {
        val bytes = jpeg(2_048)
        val camera = usb(CameraObject("DSCF0001.JPG", bytes))
        withPart { part ->
            part.writeBytes(bytes.copyOf(700))
            val transfer = PartFileTransfer(availableSpace = { 500L }, commitBlock = { _, _ -> error("unexpected write") })
            val noSpace = assertFailsWith<ProtocolFailure> {
                transfer.receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { _, _ -> error("unexpected read") }
            }
            assertEquals(FailureLayer.STORAGE_MEDIA, noSpace.layer)
            assertEquals(FailureReason.STORAGE_LOW, noSpace.reason)
            assertEquals(bytes.size - 512L, noSpace.requiredBytes)
            assertEquals(500L, noSpace.availableBytes)
            assertEquals(700L, part.length())

            val required = bytes.size + PartFileTransfer.PUBLISH_RESERVE_BYTES
            assertEquals(required,
                assertFailsWith<ProtocolFailure> { PartFileTransfer.requirePublicationSpace(bytes.size.toLong(), required - 1) }
                    .requiredBytes)
            PartFileTransfer.requirePublicationSpace(bytes.size.toLong(), required)

            val refutedDigest = assertFailsWith<ProtocolFailure> {
                FujiUsbSession(camera.connect()).useSession {
                    PartFileTransfer().receive(part, MediaKind.JPG, bytes.size.toLong(), 1024, "0".repeat(64)) { offset, count ->
                        readPartial(it.single(), offset, count)
                    }
                }
            }
            assertEquals(FailureReason.SHA256_MISMATCH, refutedDigest.reason)
            assertEquals(0L, part.length())
        }
    }

    @Test
    fun defaultSpaceCheckUsesDirectoryUsableSpaceWithoutFileStoreLookupAndHonorsExactThreshold() = runTest {
        val bytes = jpeg(1_400)
        val folder = Files.createTempDirectory("fujilink-space-test-").toFile()
        val part = File(folder, "nested.part")
        try {
            val camera = usb(CameraObject("DSCF0001.JPG", bytes))
            assertTrue(folder.usableSpace >= bytes.size.toLong())
            FujiUsbSession(camera.connect()).useSession {
                val done = PartFileTransfer().receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { offset, count ->
                    readPartial(it.single(), offset, count)
                }
                assertEquals(bytes.size.toLong(), done.length)
                assertContentEquals(bytes, part.readBytes())
            }

            part.writeBytes(bytes.copyOf(512))
            val remaining = bytes.size - 512L
            val tooTight = PartFileTransfer(availableSpace = { remaining - 1L }, commitBlock = { _, _ -> error("unexpected write") })
            assertEquals(FailureReason.STORAGE_LOW, assertFailsWith<ProtocolFailure> {
                tooTight.receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { _, _ -> error("unexpected read") }
            }.reason)

            val fresh = usb(CameraObject("DSCF0001.JPG", bytes))
            FujiUsbSession(fresh.connect()).useSession {
                val exact = PartFileTransfer(availableSpace = { remaining }, commitBlock = { file, block ->
                    file.write(block)
                    file.fd.sync()
                }).receive(part, MediaKind.JPG, bytes.size.toLong(), 1024) { offset, count ->
                    readPartial(it.single(), offset, count)
                }
                assertEquals(512L, exact.resumeOffset)
                assertContentEquals(bytes, part.readBytes())
            }
        } finally {
            part.delete()
            folder.delete()
        }
    }

    @Test
    fun cancellationDuringAnExchangeStillWritesCloseInNonCancellableCleanup() = runTest {
        val camera = usb(CameraObject("DSCF0001.JPG", jpeg(2_000))).apply { stallReplyAfter = Op.PARTIAL }
        val job = launch { FujiUsbSession(camera.connect()).useSession { readPartial(it.single(), 0, 512) } }
        runCurrent()
        assertEquals(Op.PARTIAL, camera.commands.last().opcode)
        job.cancelAndJoin()
        assertEquals(1, camera.closeWriteAttempts)
        assertEquals(Op.CLOSE, camera.commands.last().opcode)
        assertTrue(camera.closed)
    }

    @Test
    fun malformedCatalogClosesTheOwnedUsbSessionAnd201eIdentifiesAStaleSession() = runTest {
        val invalid = usb(CameraObject("DSCF0001.JPG", jpeg()), Fault.MALFORMED_HANDLES)
        assertEquals(FailureReason.BAD_PACKET,
            assertFailsWith<ProtocolFailure> { FujiUsbSession(invalid.connect()).useSession { error("bad catalog") } }.reason)
        assertEquals(listOf(Op.OPEN, Op.HANDLES, Op.CLOSE), invalid.commands.map { it.opcode })
        assertTrue(Fault.MALFORMED_HANDLES in invalid.observedFaults)
        assertTrue(invalid.closed)

        val stale = usb(CameraObject("DSCF0001.JPG", jpeg()), Fault.USB_SESSION_ALREADY_OPEN)
        val failure = assertFailsWith<ProtocolFailure> {
            FujiUsbSession(stale.connect()).useSession { error("this session is already occupied") }
        }
        assertEquals(FailureReason.USB_SESSION_ALREADY_OPEN, failure.reason)
        assertEquals(0x201E, failure.ptpCode)
        assertEquals(listOf(Op.OPEN), stale.commands.map { it.opcode })
        assertTrue(Fault.USB_SESSION_ALREADY_OPEN in stale.observedFaults)
        assertTrue(stale.closed)
    }

    @Test
    fun malformedContainerLengthOrTidPoisonsOnlyThatSession() = runTest {
        for (fault in listOf(Fault.WRONG_TRANSACTION, Fault.OVERSIZED_CONTAINER)) {
            val camera = usb(CameraObject("DSCF0001.JPG", jpeg(2000)), fault)
            FujiUsbSession(camera.connect()).useSession {
                val failure = assertFailsWith<ProtocolFailure> { readPartial(it.single(), 0, 512) }
                assertEquals(FailureReason.BAD_PACKET, failure.reason)
                assertEquals(FailureReason.SESSION_LOST, assertFailsWith<ProtocolFailure> { describe(it.single()) }.reason)
            }
            assertEquals(1, camera.closeWriteAttempts)
            assertTrue(fault in camera.observedFaults)
            assertTrue(camera.closed)
        }
    }

    @Test
    fun deviceInfoSuppliesModelFirmwareAndSupportedOperationsWithoutPersistingSerials() = runTest {
        val camera = usb(CameraObject("DSCF0001.JPG", jpeg()))
        FujiUsbSession(camera.connect()).useSession {
            val info = getDeviceInfo()
            assertEquals("FUJIFILM", info.manufacturer)
            assertEquals("X-T30 III", info.model)
            assertEquals("1.10", info.firmwareVersion)
            assertEquals(listOf(0x3801, 0xb103), info.imageFormats)
            assertTrue(Op.PARTIAL in info.supportedOperations)
            assertFalse(info.toString().contains("fixture-id"))
            val profile = CameraCapabilityProfile.fromDeviceInfo(info)
            assertEquals(info.model, profile.model)
            assertEquals(info.firmwareVersion, profile.firmwareVersion)
            assertEquals(WifiObjectSizeLayout.STANDARD, profile.wifiObjectSizeLayout)
            assertEquals(WifiObjectSizeLayout.LEGACY_SENTINEL,
                CameraCapabilityProfile.fromDeviceInfo(info.copy(model = "older model")).wifiObjectSizeLayout)
        }
        assertTrue(camera.commands.any { it.opcode == Op.DEVICE_INFO })

        val malformed = usb(CameraObject("DSCF0001.JPG", jpeg())).apply {
            deviceInfoData = deviceInfoData.copyOf(9)
        }
        assertEquals(FailureReason.BAD_PACKET, assertFailsWith<ProtocolFailure> {
            FujiUsbSession(malformed.connect()).useSession { getDeviceInfo() }
        }.reason)
        assertEquals(Op.CLOSE, malformed.commands.last().opcode)
    }

    @Test
    fun replacementCardWithReusedHandleNameAndSizeExposesDifferentIdentityMetadata() = runTest {
        val file = CameraObject("DSCF0001.JPG", jpeg(1500))
        val before = FujiUsbSession(usb(file).connect()).useSession { describe(it.single()) }
        val swapped = usb(file, Fault.CARD_RENUMBERED)
        val after = FujiUsbSession(swapped.connect()).useSession { describe(it.single()) }
        assertEquals(before.handle, after.handle)
        assertEquals(before.filename, after.filename)
        assertEquals(before.size, after.size)
        assertNotEquals(before.storageId, after.storageId)
        assertNotEquals(before.captureDate, after.captureDate)
        assertTrue(Fault.CARD_RENUMBERED in swapped.observedFaults)
    }

    private fun usb(file: CameraObject, vararg faults: Fault): FakeFujiCamera =
        FakeFujiCamera(mapOf(HANDLE to file), Mode.USB, faults.toSet())

    private suspend inline fun <T> withPart(block: (File) -> T): T {
        val part = Files.createTempFile("fujilink-test-", ".part").toFile()
        try {
            return block(part)
        } finally {
            part.delete()
        }
    }
}
