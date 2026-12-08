package com.fujilink.app

import android.Manifest.permission
import android.app.Application
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.fujilink.app.integration.DiagnosticFileProvider
import com.fujilink.app.service.FujiTransferForegroundService
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ManifestTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun mergedManifestSupportsConnectedDeviceWithoutLocationOrBackup() {
        val pm = app.packageManager
        val pack = pm.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        val permissions = assertNotNull(pack.requestedPermissions).toSet()
        assertFalse(permission.ACCESS_FINE_LOCATION in permissions)
        assertFalse(permission.ACCESS_COARSE_LOCATION in permissions)
        assertTrue(permissions.containsAll(listOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT,
            permission.NEARBY_WIFI_DEVICES, permission.POST_NOTIFICATIONS, permission.FOREGROUND_SERVICE,
            permission.FOREGROUND_SERVICE_CONNECTED_DEVICE)))
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)

        val service = pm.getServiceInfo(ComponentName(app, FujiTransferForegroundService::class.java),
            PackageManager.ComponentInfoFlags.of(0))
        assertFalse(service.exported)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
    }

    @Test
    fun usbAttachFilterMatchesOnlyTheFujifilmVendorAcrossProducts() {
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_META_DATA
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val activity = assertNotNull(info.activities).single { it.name == MainActivity::class.java.name }
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, activity.launchMode)
        val xmlId = activity.metaData.getInt(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        assertEquals(R.xml.usb_device_filter, xmlId)
        app.resources.getXml(xmlId).use { xml ->
            val tags = mutableListOf<String>()
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.START_TAG) {
                    tags += xml.name
                    if (xml.name == "usb-device") {
                        assertEquals(1, xml.attributeCount)
                        assertEquals(0x04CB, xml.getAttributeIntValue(null, "vendor-id", -1))
                    }
                }
            }
            assertEquals(listOf("resources", "usb-device"), tags)
        }
    }

    @Test
    fun providerGrantsDiagnosticFilesOnly() {
        val authority = "${app.packageName}.diagnostics"
        val flags = PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        val provider = assertNotNull(info.providers).single { it.name == DiagnosticFileProvider::class.java.name }
        assertEquals(authority, provider.authority)
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        app.contentResolver.getType(Uri.parse("content://$authority/diagnostics/sample.jsonl"))
        val export = File(app.cacheDir, "diagnostics/sample.jsonl")
        val uri = FileProvider.getUriForFile(app, authority, export)
        assertEquals("content://$authority/diagnostics/sample.jsonl", uri.toString())
        val privateFiles = listOf(File(app.filesDir, "part/checkpoint.part"), app.getDatabasePath("fujilink.db"),
            File(app.cacheDir, "thumbnail.jpg"), File(app.cacheDir, "diagnostics/../thumbnail.jpg"),
            File(app.cacheDir, "diagnosticsOther/file.jsonl"))
        for (file in privateFiles) assertFailsWith<IllegalArgumentException> { FileProvider.getUriForFile(app, authority, file) }
    }

    @Test
    fun wirelessPermissionRequestsHonorTheSdkWithoutRequestingLocationOrNotifications() {
        val newer = wirelessPermissions()
        val sdk = Build.VERSION.SDK_INT
        val android12 = try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 31)
            wirelessPermissions()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
        assertEquals(setOf(permission.BLUETOOTH_SCAN, permission.BLUETOOTH_CONNECT), android12.toSet())
        assertEquals(android12.size + 1, newer.size)
        assertContains(newer, permission.NEARBY_WIFI_DEVICES)
    }
}
