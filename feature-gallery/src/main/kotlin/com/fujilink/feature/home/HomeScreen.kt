package com.fujilink.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.feature.ui.FailureCard
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.ui.formatBytes
import com.fujilink.feature.ui.screenInsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onOpenGallery: (ConnectionState.Ready) -> Unit,
    onConnectUsb: (cameraKey: String?) -> Unit,
    onSystemAction: (UiErrorAction) -> Unit,
    modifier: Modifier = Modifier,
    onWirelessAction: (WirelessAction) -> Unit = viewModel::runWirelessAction,
    onDisconnect: () -> Unit = viewModel::disconnect,
    connectionPermissionCard: (@Composable () -> Unit)? = null,
    pairingGuide: Boolean = false,
    onPairingGuideShown: () -> Unit = {},
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val openGallery by rememberUpdatedState(onOpenGallery)
    var help by rememberSaveable { mutableStateOf<UiErrorAction?>(null) }
    var deleting by remember { mutableStateOf<SavedCamera?>(null) }
    val ready = ui.connection as? ConnectionState.Ready
    LaunchedEffect(viewModel) { viewModel.openGallery.collect { openGallery(it) } }
    LaunchedEffect(pairingGuide) {
        if (pairingGuide) {
            help = UiErrorAction.PAIRING_STEPS
            onPairingGuideShown()
        }
    }

    val errorAction: (UiErrorAction) -> Unit = { action ->
        when (action) {
            UiErrorAction.MANUAL_WIFI, UiErrorAction.PAIRING_STEPS -> help = action
            UiErrorAction.SEARCH -> onWirelessAction(WirelessAction.Retry(pair = true))
            UiErrorAction.RETRY_WIFI -> onWirelessAction(WirelessAction.Retry())
            UiErrorAction.RECONNECT, UiErrorAction.RETRY -> {
                if (ui.usbAttached && ui.savedCameras.isEmpty()) onConnectUsb(null)
                else onWirelessAction(WirelessAction.Retry())
            }
            UiErrorAction.RECONNECT_USB -> onConnectUsb(ready?.cameraKey)
            UiErrorAction.RESUME -> viewModel.resumePending(onConnectUsb, onWirelessAction)
            else -> onSystemAction(action)
        }
    }

    Scaffold(
        modifier = modifier, contentWindowInsets = screenInsets,
        topBar = { TopAppBar(title = { Text("FujiLink") }) },
    ) { insets ->
        LazyColumn(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.usbAttached || ready?.mode == TransportMode.USB) item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("检测到 USB-C 富士相机", style = MaterialTheme.typography.titleLarge)
                        Text("高速导入 RAW、JPG 和 MOV", style = MaterialTheme.typography.bodyMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                            Button(enabled = !ui.connecting && !ui.cancelling, onClick = {
                                if (ready?.mode == TransportMode.USB) openGallery(ready) else onConnectUsb(null)
                            }) { Text("立即打开相册") }
                            if (ready?.mode == TransportMode.USB) {
                                TextButton(enabled = !ui.cancelling, onClick = onDisconnect) { Text("断开连接") }
                            }
                        }
                    }
                }
            }
            connectionPermissionCard?.let { card -> item { card() } }
            if (ui.connecting || ui.cancelling) item { ConnectionProgress(ui, viewModel::cancelConnection) }
            ui.error?.let { error -> item { FailureCard(error, onAction = errorAction) } }
            if (ui.pendingCount > 0) item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("还有 ${ui.pendingCount} 项未传完", style = MaterialTheme.typography.titleMedium)
                        if (ui.checkpointBytes > 0) {
                            Text("已保存 ${formatBytes(ui.checkpointBytes)} 的断点进度", style = MaterialTheme.typography.bodyMedium)
                        }
                        TextButton(enabled = !ui.connecting && !ui.cancelling, onClick = {
                            viewModel.resumePending(onConnectUsb, onWirelessAction)
                        }) {
                            Text("连机后继续")
                        }
                    }
                }
            }
            if (ready?.mode == TransportMode.WIFI) item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { openGallery(ready) }) { Text("打开相机相册") }
                    OutlinedButton(enabled = !ui.cancelling, onClick = onDisconnect) { Text("断开连接") }
                }
            }
            if (ui.savedCameras.isNotEmpty()) item { Text("已配对相机", style = MaterialTheme.typography.titleMedium) }
            items(ui.savedCameras, key = SavedCamera::cameraKey) { camera ->
                val activeWifi = ready?.mode == TransportMode.WIFI && ready.cameraKey == camera.cameraKey
                CameraCard(camera, enabled = !ui.connecting && !ui.cancelling,
                    connected = activeWifi,
                    onConnect = { onWirelessAction(WirelessAction.Connect(camera.cameraKey)) },
                    onOpenGallery = { if (ready != null) openGallery(ready) },
                    onDisconnect = onDisconnect,
                    onPair = { onWirelessAction(WirelessAction.Connect(camera.cameraKey, pair = true)) },
                    onDelete = { deleting = camera },
                )
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onWirelessAction(WirelessAction.Add) }, enabled = !ui.connecting && !ui.cancelling) {
                        Text("添加新相机")
                    }
                    TextButton(onClick = { help = UiErrorAction.MANUAL_WIFI }) { Text("手动连接热点") }
                }
            }
        }
    }

    deleting?.let { camera ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删除 ${camera.name} 的档案？") },
            text = { Text("再次使用无线连接时需要重新搜索这台相机。") },
            confirmButton = { TextButton(onClick = {
                viewModel.deleteProfile(camera.cameraKey)
                deleting = null
            }) { Text("删除档案") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }

    help?.let { action ->
        val manual = action == UiErrorAction.MANUAL_WIFI
        AlertDialog(
            onDismissRequest = { help = null },
            title = { Text(if (manual) "手动连接相机热点" else "配对相机") },
            text = {
                Text(if (manual) {
                    "让相机停在无线传输界面，在系统 Wi-Fi 设置中按相机屏幕上的提示连接。若提示热点没有互联网，请选择保持连接，然后返回 FujiLink 重试。"
                } else "在相机的连接设置中开启蓝牙配对，随后在 FujiLink 添加相机。手机出现配对请求时，请核对相机上的六位数字并确认。")
            },
            confirmButton = {
                TextButton(onClick = {
                    help = null
                    if (manual) onSystemAction(UiErrorAction.MANUAL_WIFI) else onWirelessAction(WirelessAction.Retry(pair = true))
                }, enabled = manual || !ui.connecting) { Text(if (manual) "打开系统 Wi-Fi 设置" else "搜索相机") }
            },
            dismissButton = { TextButton(onClick = { help = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun CameraCard(
    camera: SavedCamera,
    enabled: Boolean,
    connected: Boolean,
    onConnect: () -> Unit,
    onOpenGallery: () -> Unit,
    onDisconnect: () -> Unit,
    onPair: () -> Unit,
    onDelete: () -> Unit,
) {
    Card {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(camera.name, style = MaterialTheme.typography.titleLarge)
            if (camera.lastConnectedAt > 0) {
                val last = remember(camera.lastConnectedAt) {
                    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(Locale.SIMPLIFIED_CHINESE)
                        .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(camera.lastConnectedAt))
                }
                Text("上次连接 $last", style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (connected) {
                    Button(enabled = enabled, onClick = onOpenGallery) { Text("打开相册") }
                    OutlinedButton(onClick = onDisconnect) { Text("断开连接") }
                } else {
                    Button(enabled = enabled, onClick = onConnect) { Text("无线快传连接") }
                }
                TextButton(enabled = enabled, onClick = onPair) { Text("重新配对") }
                TextButton(enabled = enabled, onClick = onDelete) { Text("删除") }
            }
        }
    }
}

@Composable
private fun ConnectionProgress(ui: HomeUiState, onCancel: () -> Unit) {
    val usb = (ui.connection as? ConnectionState.SessionOpening)?.mode == TransportMode.USB
    val steps = if (usb) listOf(ConnectionStep.CATALOG) else ConnectionStep.entries
    Card {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when (val link = ui.connection) {
                    is ConnectionState.Recovering -> "正在自动重连（第 ${link.attempt} 次）"
                    ConnectionState.BlePairing -> "请在相机和手机上确认配对码"
                    else -> if (ui.cancelling) "正在释放连接" else "正在连接相机"
                }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = !ui.cancelling, onClick = onCancel) { Text("取消") }
            }
            for (step in steps) {
                val current = ui.progress?.takeIf { it.step == step }
                val completed = (ui.progress?.step?.ordinal ?: -1) > step.ordinal
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (completed) "✓  ${step.title}" else step.title, Modifier.weight(1f),
                        color = if (current != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    current?.let {
                        Text(String.format(Locale.ROOT, "%.1f 秒", it.elapsedMs / 1_000.0), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
