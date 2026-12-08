package com.fujilink.app.integration

import android.app.PendingIntent
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import com.fujilink.app.FujiLinkApplication
import com.fujilink.core.protocol.error.FailureReason
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowUsbManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FujiLinkApplication::class, shadows = [UsbPermissionShadow::class, UsbSerialShadow::class])
class UsbCameraManagerTest {
    @Test
    fun attachmentListsOnlyFujiPtpAndPermissionResultRequiresAPlatformGrant() = withUsb { app, usb, results ->
        val supported = camera("/dev/bus/usb/001/001")
        val otherVendor = camera("/dev/bus/usb/001/002", vendor = 0x1234)
        usb.addOrUpdateUsbDevice(otherVendor, false)
        app.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED))
        idleMain()
        assertFalse(app.container.data.connection.usbAttached.value)

        usb.addOrUpdateUsbDevice(supported, false)
        app.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED))
        idleMain()
        assertTrue(app.container.data.connection.usbAttached.value)

        app.container.usb.requestConnection(null)
        idleMain()
        val denied = assertNotNull(usb.callback)
        val callback = shadowOf(denied).savedIntent
        assertEquals(app.packageName, callback.`package`)
        assertFalse(denied.isImmutable)
        denied.send(app, 0, permissionReply(supported, true))
        idleMain()
        assertEquals(UsbConnectionResult.Failed(FailureReason.USB_DENIED), results.single())

        app.container.usb.requestConnection(null)
        idleMain()
        usb.addOrUpdateUsbDevice(supported, true)
        assertNotNull(usb.callback).send(app, 0, permissionReply(supported, true))
        idleMain()
        val authorized = assertIs<UsbConnectionResult.Authorized>(results.last())
        assertTrue(app.container.usb.claim(authorized))
        assertTrue(authorized.cameraKey.startsWith("usb-"))
        assertFalse("CAMERA-1234" in authorized.cameraKey)

        usb.removeUsbDevice(supported)
        app.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, supported))
        idleMain()
        assertFalse(app.container.data.connection.usbAttached.value)
        assertFalse(app.container.usb.claim(authorized))
    }

    @Test
    fun systemAttachIntentUsesStableAuthorizedIdentityAcrossUsbAddresses() = withUsb { app, usb, results ->
        val first = camera("/dev/bus/usb/001/003")
        usb.addOrUpdateUsbDevice(first, true)
        app.container.usb.handleActivityIntent(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, first))
        idleMain()
        val key = assertIs<UsbConnectionResult.Authorized>(results.single()).cameraKey

        usb.removeUsbDevice(first)
        val second = camera("/dev/bus/usb/001/004")
        usb.addOrUpdateUsbDevice(second, true)
        app.container.usb.requestConnection(key)
        idleMain()
        assertEquals(key, assertIs<UsbConnectionResult.Authorized>(results.last()).cameraKey)

        app.container.usb.requestConnection("usb-${UUID.randomUUID()}")
        idleMain()
        assertEquals(UsbConnectionResult.WrongCamera, results.last())

        usb.removeUsbDevice(second)
        val otherBody = camera("/dev/bus/usb/001/005", serial = "CAMERA-5678")
        usb.addOrUpdateUsbDevice(otherBody, true)
        app.container.usb.requestConnection(null)
        idleMain()
        assertNotEquals(key, assertIs<UsbConnectionResult.Authorized>(results.last()).cameraKey)
    }

    private fun withUsb(block: (FujiLinkApplication, UsbPermissionShadow, MutableList<UsbConnectionResult>) -> Unit) {
        val app = RuntimeEnvironment.getApplication() as FujiLinkApplication
        val manager = assertNotNull(app.getSystemService(UsbManager::class.java))
        val usb = Shadow.extract<UsbPermissionShadow>(manager)
        val results = mutableListOf<UsbConnectionResult>()
        val scope = MainScope()
        scope.launch { app.container.usb.connectionResults.collect { results += it } }
        try {
            block(app, usb, results)
        } finally {
            scope.cancel()
        }
    }

    private fun permissionReply(device: UsbDevice, granted: Boolean) = Intent()
        .putExtra(UsbManager.EXTRA_DEVICE, device)
        .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, granted)

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun camera(name: String, vendor: Int = 0x04CB, serial: String = "CAMERA-1234"): UsbDevice {
        val device = Shadow.newInstanceOf(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mName", name)
        ReflectionHelpers.setField(device, "mVendorId", vendor)
        ReflectionHelpers.setField(device, "mProductId", 1)
        val stillImage = Shadow.newInstanceOf(UsbInterface::class.java)
        ReflectionHelpers.setField(stillImage, "mClass", UsbConstants.USB_CLASS_STILL_IMAGE)
        ReflectionHelpers.setField(stillImage, "mEndpoints", arrayOf(bulkEndpoint(0x01), bulkEndpoint(0x81)))
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(stillImage))
        Shadow.extract<UsbSerialShadow>(device).serial = serial
        return device
    }

    private fun bulkEndpoint(address: Int) = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
        ClassParameter.from(Int::class.javaPrimitiveType, address),
        ClassParameter.from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_BULK),
        ClassParameter.from(Int::class.javaPrimitiveType, 512),
        ClassParameter.from(Int::class.javaPrimitiveType, 0),
    )
}

@Implements(UsbManager::class)
class UsbPermissionShadow : ShadowUsbManager() {
    var callback: PendingIntent? = null

    @Implementation
    fun requestPermission(device: UsbDevice, callback: PendingIntent) {
        this.callback = callback
    }
}

@Implements(UsbDevice::class)
class UsbSerialShadow {
    var serial: String? = null

    @Implementation
    fun getSerialNumber(): String? = serial
}
