package com.fujilink.feature.ui

import android.net.wifi.WifiManager
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.db.TransferJob
import java.util.Locale

enum class UiErrorAction(val label: String) {
    ENABLE_BLUETOOTH("打开蓝牙设置"), SEARCH("重新搜索"), PAIRING_STEPS("查看配对步骤"),
    ENABLE_WIFI("打开 Wi-Fi 设置"), RETRY_WIFI("重试无线连接"), MANUAL_WIFI("手动连接热点"),
    RECONNECT("重新连接"), RECONNECT_USB("重新连接 USB"), RETRY("重试"),
    REFRESH("刷新相册"), DOWNLOAD("下载原图"), MANAGE_STORAGE("管理手机存储"),
    RESUME("继续传输"), DIAGNOSTICS("查看脱敏诊断"),
}

data class UiError(
    val layer: FailureLayer,
    val title: String,
    val explanation: String,
    val primary: UiErrorAction,
    val secondary: UiErrorAction? = null,
)

object UiErrorMapper {
    fun map(failure: ProtocolFailure): UiError = with(failure) {
        fun message(title: String, explanation: String, primary: UiErrorAction, secondary: UiErrorAction? = null) =
            UiError(layer, title, explanation, primary, secondary)

        when {
            layer == FailureLayer.TCP_PTP && (ptpCode == 0x201E || reason == FailureReason.USB_SESSION_ALREADY_OPEN) ->
                message("相机 USB 会话仍被占用", "请关闭其他相机应用，重启相机后重新插入数据线。",
                    UiErrorAction.RECONNECT_USB, UiErrorAction.DIAGNOSTICS)
            layer == FailureLayer.TCP_PTP && ptpCode == 0x201D ->
                message("相机未接受读取位置", "请重新连接相机。续传时应用会预热读取，并从已保存的断点继续。",
                    UiErrorAction.RECONNECT, UiErrorAction.DIAGNOSTICS)
            else -> when (reason) {
                FailureReason.BLUETOOTH_OFF -> message("手机蓝牙未开启", "在系统设置打开蓝牙，再搜索附近的相机。",
                    UiErrorAction.ENABLE_BLUETOOTH, UiErrorAction.SEARCH)
                FailureReason.BLE_SCAN_TIMEOUT -> message("未发现相机蓝牙", "请靠近相机，确认相机已开机并进入蓝牙配对界面。",
                    UiErrorAction.SEARCH, UiErrorAction.PAIRING_STEPS)
                FailureReason.BLE_BOND_FAILED -> message("相机配对未完成", "请在手机和相机上核对并确认六位配对码。",
                    UiErrorAction.SEARCH, UiErrorAction.PAIRING_STEPS)
                FailureReason.BLE_CONNECT_FAILED, FailureReason.BLE_DISCONNECTED, FailureReason.BLE_GATT_FAILED -> {
                    if (gattStatus == 5 || gattStatus == 15) {
                        message("蓝牙配对授权失效", "请在相机和手机上确认配对授权后重新连接。",
                            UiErrorAction.SEARCH, UiErrorAction.PAIRING_STEPS)
                    } else {
                        message("相机蓝牙连接中断", "请保持相机开机并靠近手机，然后重试连接。",
                            UiErrorAction.RECONNECT, UiErrorAction.PAIRING_STEPS)
                    }
                }
                FailureReason.BLE_PROFILE_UNSUPPORTED, FailureReason.GATT_POLICY_BLOCKED ->
                    message("相机蓝牙配置无法使用", "请确认相机处于蓝牙配对模式，也可插入 USB-C 数据线。",
                        UiErrorAction.PAIRING_STEPS, UiErrorAction.DIAGNOSTICS)
                FailureReason.WIFI_OFF -> message("手机 Wi-Fi 未开启", "请打开手机 Wi-Fi 后再次连接相机。",
                    UiErrorAction.ENABLE_WIFI, UiErrorAction.RETRY_WIFI)
                FailureReason.WIFI_UNAVAILABLE -> message("未能加入相机热点", wifiExplanation(wifiFailureStatus),
                    UiErrorAction.RETRY_WIFI, UiErrorAction.MANUAL_WIFI)
                FailureReason.WIFI_LOST -> message("相机热点已断开", "保持相机开机。重新连接后，队列会接着传输。",
                    UiErrorAction.RETRY_WIFI, UiErrorAction.MANUAL_WIFI)
                FailureReason.AP_NOT_READY -> message("相机热点尚未就绪", "请保持相机在传输界面，等待其启动热点后重试。",
                    UiErrorAction.RETRY_WIFI, UiErrorAction.MANUAL_WIFI)
                FailureReason.CAMERA_APPROVAL_TIMEOUT -> message("等待相机确认超时", "请在相机屏幕上允许手机连接，再重试。",
                    UiErrorAction.RECONNECT, UiErrorAction.DIAGNOSTICS)
                FailureReason.TCP_CONNECT_FAILED, FailureReason.TCP_TIMEOUT, FailureReason.TCP_DISCONNECTED,
                FailureReason.SESSION_LOST -> message("相机通信中断", "确认相机仍开机。重连后可继续未完成的传输。",
                    UiErrorAction.RECONNECT, UiErrorAction.DIAGNOSTICS)
                FailureReason.USB_NOT_FOUND, FailureReason.USB_DISCONNECTED, FailureReason.USB_IO ->
                    message("USB 相机连接不可用", "请重新插入支持数据传输的 USB-C 线，并检查相机的 USB 图传模式。",
                        UiErrorAction.RECONNECT_USB, UiErrorAction.DIAGNOSTICS)
                FailureReason.USB_DENIED -> message("手机尚未授权 USB 相机", "重新接入相机后，在系统提示中允许 USB 访问。",
                    UiErrorAction.RECONNECT_USB, UiErrorAction.DIAGNOSTICS)
                FailureReason.USB_SESSION_ALREADY_OPEN -> error("Handled by the PTP code mapping")
                FailureReason.PTP_REFUSED -> if (ptpCode == 0x2019) {
                    message("相机正在忙", "请等待相机完成当前操作，再试一次。", UiErrorAction.RETRY)
                } else {
                    message("相机暂时拒绝读取", "请确认相机在传输模式、存储卡已插入，然后重连。",
                        UiErrorAction.RECONNECT, UiErrorAction.DIAGNOSTICS)
                }
                FailureReason.USB_UNALIGNED_OFFSET, FailureReason.PTP_POLICY_BLOCKED,
                FailureReason.BAD_PACKET, FailureReason.SHORT_READ, FailureReason.ORIGINAL_READ_NOT_PREPARED ->
                    message("相机数据读取未完成", "请重新连接相机，再试一次。",
                        UiErrorAction.RECONNECT, UiErrorAction.DIAGNOSTICS)
                FailureReason.UNSUPPORTED_MEDIA -> message("相机无法提供此文件", "请确认文件仍在卡中。RAW 或视频可通过 USB-C 导入。",
                    UiErrorAction.REFRESH)
                FailureReason.PREVIEW_TOO_LARGE -> message("原图超出预览大小上限", "可以继续看缩略图，或下载原图到手机查看。",
                    UiErrorAction.DOWNLOAD)
                FailureReason.SOURCE_CHANGED -> message("相机文件已变动", "请刷新相册再重选要传输的文件。", UiErrorAction.REFRESH)
                FailureReason.STORAGE_LOW -> message("手机存储空间不足", storageExplanation(requiredBytes, availableBytes),
                    UiErrorAction.MANAGE_STORAGE, UiErrorAction.RESUME)
                FailureReason.PROCESS_INTERRUPTED -> message("上次传输已中断", "重新连接原相机后，可从已保存的断点继续。",
                    UiErrorAction.RESUME, UiErrorAction.DIAGNOSTICS)
                FailureReason.LENGTH_MISMATCH, FailureReason.SHA256_MISMATCH, FailureReason.BAD_MEDIA ->
                    message("文件校验未通过", "接收的文件不完整或无法识别，请重新读取。",
                        UiErrorAction.RETRY, UiErrorAction.DIAGNOSTICS)
                FailureReason.MEDIA_REJECTED, FailureReason.STORAGE_IO ->
                    message("无法写入手机存储", "请检查手机存储可用性及剩余空间，然后重试。",
                        UiErrorAction.RETRY, UiErrorAction.DIAGNOSTICS)
            }
        }
    }

    fun map(job: TransferJob): UiError? {
        val reason = job.errorCode ?: return null
        // Existing rows carry optional numeric fields. The persisted text is never displayed.
        val fields = numericDetail.findAll(job.errorDetail.orEmpty()).associate { it.groupValues[1] to it.groupValues[2] }
        return map(ProtocolFailure(
            reason = reason,
            ptpCode = fields["ptp"]?.removePrefix("0x")?.toIntOrNull(16),
            gattStatus = fields["gatt"]?.toIntOrNull(),
            wifiFailureStatus = fields["wifi"]?.toIntOrNull(),
            requiredBytes = fields["required_bytes"]?.toLongOrNull(),
            availableBytes = fields["available_bytes"]?.toLongOrNull(),
        ))
    }

    private fun wifiExplanation(status: Int?): String = when (status) {
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_ASSOCIATION -> "手机未能与热点建立连接。请靠近相机后重试。"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_AUTHENTICATION -> "相机热点认证失败。可在系统设置中按相机屏幕提示连接。"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_IP_PROVISIONING -> "手机未能从相机热点获取 IP 地址。请重新打开相机热点。"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NOT_FOUND -> "手机未搜到相机热点。确认相机正在等待无线传输。"
        WifiManager.STATUS_LOCAL_ONLY_CONNECTION_FAILURE_NO_RESPONSE -> "相机热点没有响应。请唤醒相机后重试。"
        6 -> "手机取消了连接请求。重试时请在系统弹窗确认连接。" // USER_REJECT, added in API 36.
        else -> "手机未能连接相机热点。可重试，也可从系统 Wi-Fi 设置手动连接。"
    }

    private fun storageExplanation(required: Long?, available: Long?): String = buildString {
        required?.takeIf { it > 0 }?.let { append("需要至少 ${sizeMb(it)} 可用空间。") }
        available?.takeIf { it >= 0 }?.let { append("手机目前可用 ${sizeMb(it)}。") }
        append("请腾出空间后继续传输。")
    }

    private fun sizeMb(bytes: Long) = String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

    private val numericDetail = Regex("(?:^| )(ptp|gatt|wifi|required_bytes|available_bytes)=(0x[0-9a-f]+|[0-9]+)(?= |$)")
}
