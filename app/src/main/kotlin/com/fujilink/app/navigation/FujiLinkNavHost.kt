package com.fujilink.app.navigation

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.fujilink.app.AppContainer
import com.fujilink.app.MainActivityState
import com.fujilink.app.R
import com.fujilink.app.ViewerRequestKey
import com.fujilink.app.integration.UsbConnectionResult
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.feature.gallery.GalleryScreen
import com.fujilink.feature.gallery.GalleryViewModel
import com.fujilink.feature.home.HomeScreen
import com.fujilink.feature.home.HomeViewModel
import com.fujilink.feature.home.WirelessAction
import com.fujilink.feature.settings.SettingsScreen
import com.fujilink.feature.settings.SettingsViewModel
import com.fujilink.feature.transfers.TransfersScreen
import com.fujilink.feature.transfers.TransfersViewModel
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.viewer.PhotoViewerScreen
import com.fujilink.feature.viewer.ViewerViewModel
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun FujiLinkNavHost(
    container: AppContainer,
    activityState: MainActivityState,
    home: HomeViewModel,
    wirelessGranted: StateFlow<Boolean>,
    onWirelessAction: (WirelessAction) -> Unit,
    onRequestWirelessPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onUsbResult: (UsbConnectionResult) -> Unit,
    onOpenSystemSettings: (UiErrorAction) -> Unit,
    onViewPublished: (String) -> Unit,
    onShare: (String) -> Unit,
    onExportDiagnostics: (String) -> Unit,
) {
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val transfers by container.foreground.activeCount.collectAsStateWithLifecycle(0)
    val canConnectWirelessly by wirelessGranted.collectAsStateWithLifecycle()
    val factory = container.viewModelFactory
    val gallery = viewModel<GalleryViewModel>(factory = factory)
    val transfersViewModel = viewModel<TransfersViewModel>(factory = factory)
    val settings = viewModel<SettingsViewModel>(factory = factory)
    var showPairingGuide by rememberSaveable { mutableStateOf(false) }
    var refreshGallery by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(route) {
        if (shouldClearViewerRequest(route, nav.currentDestination?.route)) activityState.viewerRequest = null
    }
    LaunchedEffect(lifecycle, nav) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.usb.connectionResults.collect { result ->
                nav.selectTab(Destination.HOME)
                onUsbResult(result)
            }
        }
    }

    val requestUsb: (String?) -> Unit = { container.usb.requestConnection(it) }
    val onErrorAction: (UiErrorAction) -> Unit = { action ->
        when (action) {
            UiErrorAction.ENABLE_BLUETOOTH, UiErrorAction.ENABLE_WIFI, UiErrorAction.MANUAL_WIFI,
            UiErrorAction.MANAGE_STORAGE -> onOpenSystemSettings(action)
            UiErrorAction.DIAGNOSTICS -> {
                settings.openDiagnostics()
                nav.selectTab(Destination.SETTINGS)
            }
            UiErrorAction.RECONNECT -> nav.selectTab(Destination.HOME)
            UiErrorAction.RECONNECT_USB -> {
                nav.selectTab(Destination.HOME)
                requestUsb(null)
            }
            UiErrorAction.PAIRING_STEPS -> {
                showPairingGuide = true
                nav.selectTab(Destination.HOME)
            }
            UiErrorAction.SEARCH, UiErrorAction.RETRY_WIFI -> {
                nav.selectTab(Destination.HOME)
                onWirelessAction(WirelessAction.Retry(pair = action == UiErrorAction.SEARCH))
            }
            UiErrorAction.RESUME -> {
                nav.selectTab(Destination.HOME)
                home.resumePending(requestUsb, onWirelessAction)
            }
            UiErrorAction.REFRESH, UiErrorAction.RETRY -> {
                refreshGallery = true
                if (nav.currentDestination?.route == VIEWER) nav.popBackStack()
                else nav.selectTab(Destination.GALLERY)
            }
            UiErrorAction.DOWNLOAD -> nav.selectTab(Destination.GALLERY)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (route != VIEWER) {
                NavigationBar {
                    for (destination in Destination.entries) {
                        val label = stringResource(destination.label)
                        NavigationBarItem(
                            selected = route == destination.route,
                            onClick = { nav.selectTab(destination) },
                            icon = {
                                val icon = painterResource(destination.icon)
                                if (destination == Destination.TRANSFERS && transfers > 0) {
                                    val description = stringResource(R.string.active_transfer_count, transfers)
                                    BadgedBox(badge = {
                                        Badge(Modifier.semantics { contentDescription = description }) { Text(transfers.toString()) }
                                    }) { Icon(icon, contentDescription = null) }
                                } else Icon(icon, contentDescription = null)
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
    ) { insets ->
        NavHost(nav, startDestination = Destination.HOME.route,
            modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
        ) {
            composable(Destination.HOME.route) {
                HomeScreen(home,
                    onOpenGallery = { ready ->
                        val current = container.data.connection.state.value as? ConnectionState.Ready
                        if (current?.sessionId == ready.sessionId) nav.selectTab(Destination.GALLERY)
                    },
                    onConnectUsb = requestUsb,
                    onSystemAction = onErrorAction,
                    onWirelessAction = onWirelessAction,
                    connectionPermissionCard = if (canConnectWirelessly) null else {
                        { WirelessPermissionCard(onRequestWirelessPermission, onOpenAppSettings) }
                    },
                    pairingGuide = showPairingGuide,
                    onPairingGuideShown = { showPairingGuide = false },
                )
            }
            composable(Destination.GALLERY.route) {
                LaunchedEffect(refreshGallery) {
                    if (refreshGallery) {
                        gallery.refresh()
                        refreshGallery = false
                    }
                }
                GalleryScreen(gallery, onOpenViewer = { request ->
                    if (nav.currentDestination?.route == Destination.GALLERY.route) {
                        activityState.viewerRequest = request
                        nav.navigate(VIEWER)
                    }
                }, onDisconnected = { nav.selectTab(Destination.HOME) }, onErrorAction = onErrorAction)
            }
            composable(Destination.TRANSFERS.route) {
                TransfersScreen(transfersViewModel, onViewPublished = onViewPublished, onShare = onShare, onErrorAction = { action ->
                    if (action == UiErrorAction.RETRY) transfersViewModel.retryFailed() else onErrorAction(action)
                })
            }
            composable(Destination.SETTINGS.route) {
                SettingsScreen(settings, onExportDiagnostics = onExportDiagnostics)
            }
            composable(VIEWER) { viewerEntry ->
                // Capture per-entry request so clearing viewerRequest on back does not trigger a second pop during exit.
                val request = remember(viewerEntry.id) { activityState.viewerRequest }
                if (request == null) {
                    // This request contains live session handles and only survives configuration changes.
                    LaunchedEffect(viewerEntry) { nav.popViewer() }
                } else {
                    val viewer = viewModel<ViewerViewModel>(factory = factory,
                        extras = MutableCreationExtras(viewerEntry.defaultViewModelCreationExtras).apply {
                            set(ViewerRequestKey, request)
                        },
                    )
                    PhotoViewerScreen(viewer,
                        onBack = { nav.popViewer() },
                        onShare = onShare, onErrorAction = onErrorAction,
                    )
                }
            }
        }
    }
}

@Composable
private fun WirelessPermissionCard(onRequest: () -> Unit, onSettings: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.wireless_permissions_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.wireless_permissions_message), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onRequest) { Text(stringResource(R.string.wireless_permissions_request)) }
                TextButton(onClick = onSettings) { Text(stringResource(R.string.open_app_settings)) }
            }
        }
    }
}

private fun NavHostController.selectTab(destination: Destination) {
    popViewer()
    if (currentDestination?.route == destination.route) return
    navigate(destination.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

internal fun NavHostController.popViewer(): Boolean =
    if (currentDestination?.route == VIEWER) popBackStack() else false

internal fun shouldClearViewerRequest(route: String?, currentDestinationRoute: String?): Boolean =
    route != null && route != VIEWER && currentDestinationRoute != VIEWER

private enum class Destination(val route: String, @StringRes val label: Int, @DrawableRes val icon: Int) {
    HOME("home", R.string.nav_home, R.drawable.ic_home),
    GALLERY("gallery", R.string.nav_gallery, R.drawable.ic_gallery),
    TRANSFERS("transfers", R.string.nav_transfers, R.drawable.ic_transfer),
    SETTINGS("settings", R.string.nav_settings, R.drawable.ic_settings),
}

private const val VIEWER = "viewer"
