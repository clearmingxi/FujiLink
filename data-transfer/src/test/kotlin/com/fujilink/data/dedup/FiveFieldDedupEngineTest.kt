package com.fujilink.data.dedup

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.TransferJob
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FiveFieldDedupEngineTest {
    private val dedup = FiveFieldDedupEngine()
    private val original = PtpObjectInfo(1u, "DSCF0001.JPG", 8_192, 0x3801, 9u, "20261208T120000")

    @Test
    fun everyFieldSeparatesImportsAndHandlesDoNotInfluenceIdentity() = runTest {
        val first = dedup.identify("camera-1", original) { error("dated files do not need a prefix") }
        val changedFields = listOf(
            first.copy(cameraKey = "camera-2"),
            first.copy(storageId = 10),
            first.copy(fileName = "DSCF0002.JPG"),
            first.copy(fileSize = 8_193),
            first.copy(captureTimeOrPrefixHash = "time:20261208T120100"),
        )
        val fingerprints = (listOf(first) + changedFields).map { dedup.fingerprint(it) }
        assertEquals(6, fingerprints.toSet().size)
        assertEquals(fingerprints.first(), dedup.fingerprint(dedup.identify("camera-1", original.copy(handle = 28u)) {
            error("cache hit should use metadata")
        }))
    }

    @Test
    fun remapRequiresSameStorageNameTrueSizeAndCaptureTimeAndRejectsAmbiguity() = runTest {
        val identity = dedup.identify("camera-1", original) { error("unexpected prefix") }
        val job = job(original, identity)
        val correct = original.copy(handle = 27u)
        val otherCard = original.copy(handle = 2u, storageId = 10u)
        val reusedNumber = original.copy(handle = 3u, captureDate = "20261208T120100")
        val reusedSecond = original.copy(handle = 4u, size = 8_193)
        assertEquals(correct, dedup.remap(job, listOf(otherCard, reusedNumber, reusedSecond, correct)) { _, _ ->
            error("dated metadata")
        })
        assertNull(dedup.remap(job, listOf(reusedNumber, reusedSecond)) { _, _ -> error("dated metadata") })
        assertNull(dedup.remap(job, listOf(correct, correct.copy(handle = 28u))) { _, _ -> error("dated metadata") })
    }

    @Test
    fun undatedObjectsHashTheOriginalPrefixAndCheckItAgainOnRemap() = runTest {
        val undated = original.copy(captureDate = "")
        val old = ByteArray(4_096) { 11 }
        val replacement = ByteArray(4_096) { 12 }
        val identity = dedup.identify("camera-1", undated) { count ->
            assertEquals(4_096, count)
            old
        }
        val job = job(undated, identity)
        val correct = undated.copy(handle = 10u)
        assertEquals(correct, dedup.remap(job, listOf(correct, undated.copy(handle = 11u))) { handle, _ ->
            if (handle == correct.handle) old else replacement
        })
        assertNull(dedup.remap(job, listOf(undated)) { _, _ -> replacement })
        val error = assertFailsWith<ProtocolFailure> { dedup.identify("camera-1", undated) { byteArrayOf(1) } }
        assertEquals(FailureReason.SHORT_READ, error.reason)
    }

    private suspend fun job(obj: PtpObjectInfo, identity: MediaIdentity) = TransferJob(
        "job", "batch", identity.cameraKey, TransportMode.WIFI, obj.handle.toLong(), identity.storageId,
        obj.filename, obj.format, obj.size, obj.captureDate, identity.captureTimeOrPrefixHash,
        dedup.fingerprint(identity), partFilePath = "part", createdAt = 0,
    )
}
