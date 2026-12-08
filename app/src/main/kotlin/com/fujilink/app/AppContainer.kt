package com.fujilink.app

import android.app.Application
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.fujilink.app.integration.DiagnosticsExport
import com.fujilink.app.integration.UsbCameraManager
import com.fujilink.app.service.TransferForeground
import com.fujilink.data.FujiLinkData
import com.fujilink.feature.gallery.GalleryViewModel
import com.fujilink.feature.home.HomeViewModel
import com.fujilink.feature.settings.SettingsViewModel
import com.fujilink.feature.transfers.TransfersViewModel
import com.fujilink.feature.viewer.ViewerRequest
import com.fujilink.feature.viewer.ViewerViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

internal class AppContainer(application: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val data = FujiLinkData(application, scope)
    val usb = UsbCameraManager(application, scope, data)
    val foreground = TransferForeground(application, scope, data)
    val diagnosticsExport = DiagnosticsExport(application)
    var requestedNotifications = false

    val viewModelFactory = viewModelFactory {
        initializer { HomeViewModel(data) }
        initializer { GalleryViewModel(data) }
        initializer { ViewerViewModel(data, checkNotNull(this[ViewerRequestKey])) }
        initializer { TransfersViewModel(data) }
        initializer { SettingsViewModel(data) }
        initializer { MainActivityState() }
    }

    fun close() {
        usb.close()
        scope.cancel()
    }
}

internal object ViewerRequestKey : CreationExtras.Key<ViewerRequest>
