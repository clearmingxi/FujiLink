package com.fujilink.core.protocol.profile

import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpDeviceInfo
import java.util.Locale

enum class WifiObjectSizeLayout {
    STANDARD,
    LEGACY_SENTINEL,
}

data class CameraCapabilityProfile(
    val model: String? = null,
    val firmwareVersion: String? = null,
    val wifiObjectSizeLayout: WifiObjectSizeLayout = WifiObjectSizeLayout.LEGACY_SENTINEL,
    val wifiResizedPreview: Boolean = true,
    val usbRafPreview: Boolean = true,
) {
    fun supportsWifiOriginal(kind: MediaKind): Boolean = kind == MediaKind.JPG

    companion object {
        const val WIFI_CHUNK_BYTES = 2 * 1024 * 1024
        const val USB_CHUNK_BYTES = 4 * 1024 * 1024

        /** Quirks are selected from the camera model. Unknown bodies use the legacy size sentinel. */
        fun fromDeviceInfo(info: PtpDeviceInfo): CameraCapabilityProfile = forModel(info.model, info.firmwareVersion)

        fun forModel(model: String?, firmwareVersion: String?): CameraCapabilityProfile {
            val normalizedModel = model?.uppercase(Locale.ROOT)?.trim()?.removePrefix("FUJIFILM ")
            return CameraCapabilityProfile(
                model = model,
                firmwareVersion = firmwareVersion,
                wifiObjectSizeLayout = if (normalizedModel in setOf("X-T30 III", "X-T30III")) {
                    WifiObjectSizeLayout.STANDARD
                } else {
                    WifiObjectSizeLayout.LEGACY_SENTINEL
                },
            )
        }
    }
}
