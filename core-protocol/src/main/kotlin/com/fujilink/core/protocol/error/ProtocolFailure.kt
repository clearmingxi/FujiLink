package com.fujilink.core.protocol.error

import java.io.IOException

enum class FailureLayer { BLE, WIFI, TCP_PTP, STORAGE_MEDIA }

enum class FailureReason(val layer: FailureLayer) {
    BLUETOOTH_OFF(FailureLayer.BLE),
    BLE_SCAN_TIMEOUT(FailureLayer.BLE),
    BLE_CONNECT_FAILED(FailureLayer.BLE),
    BLE_BOND_FAILED(FailureLayer.BLE),
    BLE_DISCONNECTED(FailureLayer.BLE),
    BLE_GATT_FAILED(FailureLayer.BLE),
    BLE_PROFILE_UNSUPPORTED(FailureLayer.BLE),
    GATT_POLICY_BLOCKED(FailureLayer.BLE),

    WIFI_OFF(FailureLayer.WIFI),
    WIFI_UNAVAILABLE(FailureLayer.WIFI),
    WIFI_LOST(FailureLayer.WIFI),

    TCP_CONNECT_FAILED(FailureLayer.TCP_PTP),
    TCP_TIMEOUT(FailureLayer.TCP_PTP),
    TCP_DISCONNECTED(FailureLayer.TCP_PTP),
    AP_NOT_READY(FailureLayer.TCP_PTP),
    CAMERA_APPROVAL_TIMEOUT(FailureLayer.TCP_PTP),
    PTP_REFUSED(FailureLayer.TCP_PTP),
    SESSION_LOST(FailureLayer.TCP_PTP),
    USB_NOT_FOUND(FailureLayer.TCP_PTP),
    USB_DENIED(FailureLayer.TCP_PTP),
    USB_IO(FailureLayer.TCP_PTP),
    USB_DISCONNECTED(FailureLayer.TCP_PTP),
    USB_SESSION_ALREADY_OPEN(FailureLayer.TCP_PTP),
    USB_UNALIGNED_OFFSET(FailureLayer.TCP_PTP),
    PTP_POLICY_BLOCKED(FailureLayer.TCP_PTP),
    BAD_PACKET(FailureLayer.TCP_PTP),
    SHORT_READ(FailureLayer.TCP_PTP),
    ORIGINAL_READ_NOT_PREPARED(FailureLayer.TCP_PTP),
    UNSUPPORTED_MEDIA(FailureLayer.TCP_PTP),
    PREVIEW_TOO_LARGE(FailureLayer.TCP_PTP),
    SOURCE_CHANGED(FailureLayer.TCP_PTP),

    STORAGE_LOW(FailureLayer.STORAGE_MEDIA),
    STORAGE_IO(FailureLayer.STORAGE_MEDIA),
    MEDIA_REJECTED(FailureLayer.STORAGE_MEDIA),
    LENGTH_MISMATCH(FailureLayer.STORAGE_MEDIA),
    BAD_MEDIA(FailureLayer.STORAGE_MEDIA),
    SHA256_MISMATCH(FailureLayer.STORAGE_MEDIA),
    PROCESS_INTERRUPTED(FailureLayer.STORAGE_MEDIA),
}

/** Structured failure codes and numeric context suitable for diagnostics. */
class ProtocolFailure(
    val reason: FailureReason,
    val ptpCode: Int? = null,
    val gattStatus: Int? = null,
    val gattOperation: Int? = null,
    val wifiFailureStatus: Int? = null,
    val requiredBytes: Long? = null,
    val availableBytes: Long? = null,
) : IOException(reason.name) {
    val layer: FailureLayer get() = reason.layer
}
