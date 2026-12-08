package com.fujilink.feature.ui

import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

class UiErrorMapperTest {
    @Test
    fun allFourLayersProduceChineseActionsAndTypicalFailuresAreDistinct() {
        val mapped = FailureReason.entries.map { UiErrorMapper.map(ProtocolFailure(it)) }
        assertEquals(FailureLayer.entries.toSet(), mapped.map { it.layer }.toSet())
        assertTrue(mapped.all { it.title.any { char -> char in '一'..'龥' } && it.explanation.isNotBlank() })
        assertEquals(UiErrorAction.ENABLE_BLUETOOTH, UiErrorMapper.map(ProtocolFailure(FailureReason.BLUETOOTH_OFF)).primary)
        assertEquals(UiErrorAction.SEARCH, UiErrorMapper.map(ProtocolFailure(FailureReason.BLE_SCAN_TIMEOUT)).primary)
        assertTrue(UiErrorMapper.map(ProtocolFailure(FailureReason.BLE_BOND_FAILED)).explanation.contains("六位"))
        assertTrue(UiErrorMapper.map(ProtocolFailure(FailureReason.BLE_GATT_FAILED, gattStatus = 5)).title.contains("配对授权"))

        val wifi = (0..6).map { UiErrorMapper.map(ProtocolFailure(FailureReason.WIFI_UNAVAILABLE, wifiFailureStatus = it)) }
        assertEquals(7, wifi.map { it.explanation }.distinct().size)
        assertTrue(wifi.all { it.primary == UiErrorAction.RETRY_WIFI && it.secondary == UiErrorAction.MANUAL_WIFI })
        assertTrue(wifi[2].explanation.contains("认证"))
        assertTrue(wifi[3].explanation.contains("IP 地址"))
        assertTrue(wifi[4].explanation.contains("未搜到"))
        assertEquals(UiErrorAction.RECONNECT_USB, UiErrorMapper.map(ProtocolFailure(FailureReason.PTP_REFUSED, ptpCode = 0x201E)).primary)
        assertTrue(UiErrorMapper.map(ProtocolFailure(FailureReason.PTP_REFUSED, ptpCode = 0x201D)).explanation.contains("预热"))
        val storage = UiErrorMapper.map(ProtocolFailure(FailureReason.STORAGE_LOW, requiredBytes = 252_000_000, availableBytes = 25_000_000))
        assertTrue(storage.explanation.contains("252.0 MB") && storage.explanation.contains("25.0 MB"))
        assertEquals(UiErrorAction.RESUME, storage.secondary)
        assertTrue(UiErrorMapper.map(ProtocolFailure(FailureReason.PROCESS_INTERRUPTED)).explanation.contains("已保存的断点"))
    }

    @Test
    fun causesAndPersistedDetailsNeverEchoCredentials() {
        val secrets = listOf("02:11:22:33:44:55", "FUJIFILM-PRIVATE-9A12", "abcdefghij0123456789")
        val detail = "ptp=0x201e mac=${secrets[0]} ssid=${secrets[1]} password=${secrets[2]}"
        val failure = ProtocolFailure(FailureReason.WIFI_UNAVAILABLE, wifiFailureStatus = 2).apply {
            initCause(IOException(detail))
        }
        val usbJob = TransferJob(
            jobId = "job", batchId = "batch", cameraKey = "camera", transportMode = TransportMode.USB,
            sessionHandle = 1, storageId = 1L, fileName = "image.JPG", formatCode = 0x3801, expectedSize = 512,
            captureTime = "", captureTimeOrPrefixHash = "prefix", dedupFingerprint = "fingerprint",
            status = JobStatus.FAILED, partFilePath = "file.part", errorLayer = FailureLayer.TCP_PTP,
            errorCode = FailureReason.PTP_REFUSED, errorDetail = detail, createdAt = 0,
        )
        val rendered = listOf(UiErrorMapper.map(failure), assertNotNull(UiErrorMapper.map(usbJob)))
        assertEquals(UiErrorAction.RECONNECT_USB, rendered.last().primary)
        for (message in rendered) for (secret in secrets) assertFalse(secret in message.toString())
    }
}
