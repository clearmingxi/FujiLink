package com.fujilink.app

import android.Manifest.permission
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.fujilink.app.integration.SystemIntents
import com.fujilink.app.integration.UsbConnectionResult
import com.fujilink.app.navigation.FujiLinkNavHost
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.feature.home.HomeViewModel
import com.fujilink.feature.home.WirelessAction
import com.fujilink.feature.ui.FujiLinkTheme
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.viewer.ViewerRequest
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException

class MainActivity : ComponentActivity() {
    private val container get() = (application as FujiLinkApplication).container
    private lateinit var state: MainActivityState
    private lateinit var home: HomeViewModel
    private val wirelessGranted = MutableStateFlow(false)

    private val wirelessPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val pending = state.pendingWireless
        state.pendingWireless = null
        state.wirelessRequestInFlight = false
        if (updateWirelessPermission()) pending?.let(::startWireless)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) container.foreground.startIfNeeded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val viewModels = ViewModelProvider(this, container.viewModelFactory)
        state = viewModels[MainActivityState::class.java]
        home = viewModels[HomeViewModel::class.java]
        updateWirelessPermission()
        setContent {
            FujiLinkTheme {
                FujiLinkNavHost(
                    container = container,
                    activityState = state,
                    home = home,
                    wirelessGranted = wirelessGranted,
                    onWirelessAction = ::withWirelessPermission,
                    onRequestWirelessPermission = { withWirelessPermission(null) },
                    onOpenAppSettings = { launch(R.string.system_settings_unavailable) { SystemIntents.appSettings(packageName) } },
                    onUsbResult = ::onUsbResult,
                    onOpenSystemSettings = { action -> launch(R.string.system_settings_unavailable) { SystemIntents.settings(action) } },
                    onViewPublished = ::viewPublished,
                    onShare = ::sharePublished,
                    onExportDiagnostics = ::exportDiagnostics,
                )
            }
        }
        if (savedInstanceState == null) container.usb.handleActivityIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        container.usb.handleActivityIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateWirelessPermission()
        container.usb.refresh()
        container.foreground.startIfNeeded()
        lifecycleScope.launch { container.data.queue.reconcilePublishedMedia() }
    }

    private fun withWirelessPermission(action: WirelessAction?) {
        val missing = missingWirelessPermissions()
        wirelessGranted.value = missing.isEmpty()
        if (missing.isEmpty()) {
            action?.let(::startWireless)
        } else if (!state.wirelessRequestInFlight) {
            state.pendingWireless = action
            state.wirelessRequestInFlight = true
            wirelessPermission.launch(missing.toTypedArray())
        }
    }

    private fun updateWirelessPermission(): Boolean = missingWirelessPermissions().isEmpty().also { wirelessGranted.value = it }

    private fun missingWirelessPermissions() = wirelessPermissions().filterNot(::hasPermission)

    private fun hasPermission(name: String) = ContextCompat.checkSelfPermission(this, name) == PackageManager.PERMISSION_GRANTED

    private fun startWireless(action: WirelessAction) {
        requestNotificationPermission()
        home.runWirelessAction(action)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !container.requestedNotifications && !hasPermission(permission.POST_NOTIFICATIONS)) {
            container.requestedNotifications = true
            notificationPermission.launch(permission.POST_NOTIFICATIONS)
        }
    }

    private fun onUsbResult(result: UsbConnectionResult) {
        when (result) {
            is UsbConnectionResult.Authorized -> {
                if (home.state.value.connecting || home.state.value.cancelling) return
                if (container.usb.claim(result)) {
                    requestNotificationPermission()
                    home.connectUsb(result.cameraKey, result.device)
                } else home.showUsbError(FailureReason.USB_DISCONNECTED)
            }
            is UsbConnectionResult.Failed -> home.showUsbError(result.reason)
            UsbConnectionResult.MultipleCameras -> message(R.string.usb_multiple_cameras)
            UsbConnectionResult.WrongCamera -> message(R.string.usb_profile_mismatch)
        }
    }

    private fun viewPublished(uri: String) = launch(R.string.view_media_unavailable) {
        SystemIntents.viewMedia(contentResolver, uri.toUri())
    }

    private fun sharePublished(uri: String) = launch(R.string.share_media_unavailable) {
        Intent.createChooser(SystemIntents.shareMedia(contentResolver, uri.toUri()), getString(R.string.share_media))
    }

    private fun exportDiagnostics(jsonl: String) {
        lifecycleScope.launch {
            val uri = try {
                withContext(Dispatchers.IO) { container.diagnosticsExport.write(jsonl) }
            } catch (_: IOException) {
                message(R.string.export_diagnostics_failed)
                return@launch
            } catch (_: JSONException) {
                message(R.string.export_diagnostics_failed)
                return@launch
            } catch (_: IllegalArgumentException) {
                message(R.string.export_diagnostics_failed)
                return@launch
            }
            launch(R.string.export_diagnostics_failed) {
                Intent.createChooser(SystemIntents.shareDiagnostics(uri), getString(R.string.share_diagnostics))
            }
        }
    }

    private fun launch(@StringRes failure: Int, intent: () -> Intent) {
        try {
            startActivity(intent())
        } catch (_: ActivityNotFoundException) {
            message(failure)
        } catch (_: SecurityException) {
            message(failure)
        } catch (_: IllegalArgumentException) {
            message(failure)
        }
    }

    private fun message(@StringRes text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}

internal class MainActivityState : ViewModel() {
    var pendingWireless: WirelessAction? = null
    var wirelessRequestInFlight = false
    var viewerRequest: ViewerRequest? = null
}

internal fun wirelessPermissions(): List<String> = buildList {
    add(permission.BLUETOOTH_SCAN)
    add(permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT >= 33) add(permission.NEARBY_WIFI_DEVICES)
}
