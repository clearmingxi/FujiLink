package com.fujilink.app.integration

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.BadParcelableException
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.ConnectionState
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface UsbConnectionResult {
    data class Authorized(val cameraKey: String, val device: UsbDevice) : UsbConnectionResult
    data class Failed(val reason: FailureReason) : UsbConnectionResult
    data object MultipleCameras : UsbConnectionResult
    data object WrongCamera : UsbConnectionResult
}

/** Receives detach and permission results for the life of the process, including during rotation. */
internal class UsbCameraManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val data: FujiLinkData,
) {
    private val platform = context.getSystemService(UsbManager::class.java)
    private val updates = Mutex()
    private val results = Channel<UsbConnectionResult>(Channel.CONFLATED)
    val connectionResults = results.receiveAsFlow()
    private val attachmentKeys = mutableMapOf<String, String>()
    private var connectingDevice: UsbDevice? = null
    private var permissionRequest: PermissionRequest? = null
    private var requestCode = 0

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> update { finishPermissionRequest(intent) }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> refresh()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> refresh()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_USB_PERMISSION)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    fun refresh() = update { }

    fun handleActivityIntent(intent: Intent) {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        update { cameras ->
            val hinted = intent.usbDevice() ?: return@update
            val camera = cameras.firstOrNull { it.isSameDevice(hinted) } ?: return@update
            val state = data.connection.state.value
            // The system picker can already grant access. Leave other live sessions in place.
            if (permissionRequest == null && (state == ConnectionState.Disconnected ||
                    state == ConnectionState.UsbAttached || state is ConnectionState.Error) && hasPermission(camera)
            ) {
                authorize(camera, requestedKey = null)
            }
        }
    }

    fun requestConnection(cameraKey: String?) = update { cameras ->
        if (permissionRequest != null) return@update
        val camera = cameras.singleOrNull() ?: cameras.singleOrNull {
            cameraKey != null && hasPermission(it) && profileKey(it) == cameraKey
        }
        when {
            cameras.isEmpty() -> results.send(UsbConnectionResult.Failed(FailureReason.USB_NOT_FOUND))
            camera == null -> results.send(UsbConnectionResult.MultipleCameras)
            hasPermission(camera) -> authorize(camera, cameraKey)
            else -> requestPermission(camera, cameraKey)
        }
    }

    /** Recheck against UsbManager immediately before handing the device to the ViewModel. */
    fun claim(authorized: UsbConnectionResult.Authorized): Boolean {
        val device = authorized.device
        val current = platform?.deviceList?.get(device.deviceName)
        if (current?.isSameDevice(device) != true || !hasPermission(current)) return false
        connectingDevice = current
        return true
    }

    fun close() {
        context.unregisterReceiver(receiver)
        permissionRequest?.callback?.cancel()
    }

    private fun update(block: suspend (List<UsbDevice>) -> Unit) = scope.launch {
        updates.withLock {
            val cameras = data.attachedUsbCameras()
            attachmentKeys.keys.retainAll(cameras.map(UsbDevice::getDeviceName).toSet())
            connectingDevice?.let { device ->
                if (cameras.none { it.isSameDevice(device) }) {
                    connectingDevice = null
                    data.connection.onUsbDetached()
                }
            }
            permissionRequest?.let { request ->
                if (cameras.none { it.isSameDevice(request.device) }) {
                    request.callback.cancel()
                    permissionRequest = null
                    results.send(UsbConnectionResult.Failed(FailureReason.USB_DISCONNECTED))
                }
            }
            block(cameras)
        }
    }

    private suspend fun requestPermission(device: UsbDevice, requestedKey: String?) {
        val manager = platform ?: return
        val token = UUID.randomUUID().toString()
        // UsbManager supplies the result extras. Scope the mutable token to this package and use it once.
        val callback = PendingIntent.getBroadcast(context, ++requestCode,
            Intent(ACTION_USB_PERMISSION).setPackage(context.packageName).putExtra(EXTRA_REQUEST_TOKEN, token),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        permissionRequest = PermissionRequest(device, requestedKey, token, callback)
        try {
            manager.requestPermission(device, callback)
        } catch (_: SecurityException) {
            failPermissionRequest(callback, FailureReason.USB_DENIED)
        } catch (_: IllegalArgumentException) {
            failPermissionRequest(callback, FailureReason.USB_DISCONNECTED)
        }
    }

    private suspend fun failPermissionRequest(callback: PendingIntent, reason: FailureReason) {
        callback.cancel()
        permissionRequest = null
        results.send(UsbConnectionResult.Failed(reason))
    }

    private suspend fun finishPermissionRequest(intent: Intent) {
        val request = permissionRequest ?: return
        if (intent.getStringExtra(EXTRA_REQUEST_TOKEN) != request.token) return
        permissionRequest = null
        val reply = intent.usbDevice()
        if (reply?.isSameDevice(request.device) == true &&
            intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && hasPermission(request.device)
        ) {
            authorize(request.device, request.requestedKey)
        } else {
            results.send(UsbConnectionResult.Failed(FailureReason.USB_DENIED))
        }
    }

    private suspend fun authorize(device: UsbDevice, requestedKey: String?) {
        val key = profileKey(device)
        results.send(if (requestedKey == null || requestedKey == key) UsbConnectionResult.Authorized(key, device)
            else UsbConnectionResult.WrongCamera)
    }

    private fun profileKey(device: UsbDevice): String {
        val serial = try {
            device.serialNumber?.trim()?.takeIf(String::isNotEmpty)
        } catch (_: SecurityException) {
            null
        }
        // The serial distinguishes bodies of the same model. Without a serial only trust this attachment.
        if (serial == null) return attachmentKeys.getOrPut(device.deviceName) { "usb-${UUID.randomUUID()}" }
        val bytes = MessageDigest.getInstance("SHA-256").digest("${device.vendorId}:$serial".toByteArray(Charsets.UTF_8))
        return "usb-${bytes.joinToString("") { "%02x".format(it) }}"
    }

    private fun hasPermission(device: UsbDevice): Boolean = platform?.hasPermission(device) == true

    private fun UsbDevice.isSameDevice(other: UsbDevice): Boolean =
        deviceName == other.deviceName && vendorId == other.vendorId && productId == other.productId

    private fun Intent.usbDevice(): UsbDevice? = try {
        IntentCompat.getParcelableExtra(this, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    } catch (_: BadParcelableException) {
        null
    }

    private data class PermissionRequest(
        val device: UsbDevice, val requestedKey: String?, val token: String, val callback: PendingIntent,
    )

    companion object {
        private const val ACTION_USB_PERMISSION = "com.fujilink.app.USB_PERMISSION"
        private const val EXTRA_REQUEST_TOKEN = "request_token"
    }
}
