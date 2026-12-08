package com.fujilink.feature.gallery

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.queue.TransferState
import com.fujilink.feature.ui.FailureCard
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.ui.formatBytes
import com.fujilink.feature.ui.formatRate
import com.fujilink.feature.ui.screenInsets
import com.fujilink.feature.viewer.ViewerRequest
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    viewModel: GalleryViewModel,
    onOpenViewer: (ViewerRequest) -> Unit,
    onDisconnected: () -> Unit,
    onErrorAction: (UiErrorAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val images by viewModel.images.collectAsStateWithLifecycle()
    val transfer by viewModel.transferState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val sessionId = ui.session?.sessionId
    val mode = ui.session?.mode
    val (initialIndex, initialOffset) = remember(sessionId) { viewModel.scrollPosition(sessionId) }
    val grid = key(sessionId) {
        rememberLazyGridState(
            initialFirstVisibleItemIndex = initialIndex,
            initialFirstVisibleItemScrollOffset = initialOffset,
        )
    }
    var selecting by rememberSaveable(sessionId?.toString()) { mutableStateOf(false) }
    var linkDetails by remember { mutableStateOf(false) }
    val latestDays by rememberUpdatedState(ui.days)
    val selectionOrder = remember(ui.selected) { ui.selected.withIndex().associate { it.value to it.index + 1 } }

    DisposableEffect(sessionId, grid, viewModel) {
        onDispose {
            if (sessionId != null) {
                viewModel.saveScrollPosition(sessionId, grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
            }
        }
    }

    LaunchedEffect(viewModel, sessionId, ui.filter, grid, lifecycle) {
        if (sessionId == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                snapshotFlow {
                    val layout = grid.layoutInfo
                    val visibleKeys = if (grid.isScrollInProgress) emptySet()
                    else layout.visibleItemsInfo.mapNotNull { it.key as? Long }.toSet()
                    Triple(grid.isScrollInProgress, layout.viewportSize, visibleKeys)
                }.collect { (scrolling, _, _) ->
                    if (!scrolling) withFrameNanos { }
                    val visible = if (grid.isScrollInProgress) emptySet()
                    else grid.layoutInfo.visibleItemsInfo.mapNotNull { (it.key as? Long)?.toUInt() }.toSet()
                    // Re-evaluate after layout settles so resolved sections never strand blank placeholders on screen.
                    val handles = latestDays.asSequence().flatMap { it.cells.asSequence() }
                        .filter { it.handle in visible }.flatMap { it.handles.asSequence() }.toList()
                    viewModel.updateViewport(sessionId, handles, grid.isScrollInProgress)
                }
            } finally {
                viewModel.clearViewport(sessionId)
            }
        }
    }
    LaunchedEffect(ui.message) {
        val message = ui.message ?: return@LaunchedEffect
        if (ui.selected.isEmpty()) selecting = false
        snackbar.showSnackbar(message)
        viewModel.dismissMessage(message)
    }

    val disconnect: () -> Unit = {
        scope.launch {
            viewModel.disconnect()
            onDisconnected()
        }
    }
    val errorAction: (UiErrorAction) -> Unit = { action ->
        if (action == UiErrorAction.REFRESH && mode == TransportMode.WIFI) viewModel.refresh()
        else if (action == UiErrorAction.RETRY && ui.selected.isNotEmpty()) viewModel.enqueueSelection()
        else onErrorAction(action)
    }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = screenInsets,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (mode != null && (selecting || ui.selected.isNotEmpty())) {
                SelectionBar(ui, onDownload = viewModel::enqueueSelection, onClear = {
                    viewModel.clearSelection()
                    selecting = false
                })
            }
        },
    ) { inset ->
        Column(Modifier.fillMaxSize().padding(inset).consumeWindowInsets(inset)) {
            if (mode == null) {
                Column(Modifier.padding(16.dp)) {
                    ui.error?.let { FailureCard(it, errorAction) }
                    Text("相机相册未连接", style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onDisconnected) { Text("返回连接页") }
                }
                return@Column
            }
            GalleryToolbar(
                ui, mode, onLinkDetails = { linkDetails = true }, onDisconnect = disconnect,
                onRefresh = viewModel::refresh, onSelect = { selecting = true }, onFilter = viewModel::selectFilter,
            )
            ui.error?.let { FailureCard(it, errorAction, Modifier.padding(horizontal = 12.dp)) }
            val gridContent: @Composable () -> Unit = {
                GalleryGrid(
                    ui.days, grid, images, selectionOrder, onSelectDay = viewModel::selectDay,
                    onOpen = { cell ->
                        if (selecting || ui.selected.isNotEmpty()) viewModel.toggleSelection(cell)
                        else viewModel.openViewer(cell)?.let(onOpenViewer)
                    },
                    onSelect = { cell ->
                        selecting = true
                        viewModel.toggleSelection(cell)
                    },
                )
            }
            if (mode == TransportMode.WIFI) {
                PullToRefreshBox(isRefreshing = ui.refreshing, onRefresh = viewModel::refresh, modifier = Modifier.weight(1f)) {
                    gridContent()
                }
            } else Box(Modifier.weight(1f)) { gridContent() }
        }
    }

    if (linkDetails && mode != null) {
        AlertDialog(
            onDismissRequest = { linkDetails = false },
            title = { Text(mode.label) },
            text = {
                val running = transfer as? TransferState.Running
                Text(if (running == null) "当前相机已连接" else "当前传输速率 ${formatRate(running.megabytesPerSecond)}")
            },
            confirmButton = { TextButton(onClick = { linkDetails = false }) { Text("关闭") } },
            dismissButton = {
                TextButton(onClick = {
                    linkDetails = false
                    disconnect()
                }) { Text("断开连接") }
            },
        )
    }
}

@Composable
private fun GalleryToolbar(
    ui: GalleryUiState,
    mode: TransportMode,
    onLinkDetails: () -> Unit,
    onDisconnect: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: () -> Unit,
    onFilter: (GalleryFilter) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            AssistChip(onClick = onLinkDetails, label = { Text(mode.label) })
            if (mode == TransportMode.WIFI) {
                TextButton(onClick = onRefresh, enabled = !ui.refreshing) { Text("刷新") }
            }
            TextButton(onClick = onSelect) { Text("多选") }
            TextButton(onClick = onDisconnect) { Text("断开") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (filter in GalleryFilter.entries) {
                FilterChip(
                    selected = ui.filter == filter, onClick = { onFilter(filter) },
                    label = { Text(filter.label) }, enabled = filter.availableIn(mode),
                )
            }
        }
        if (mode == TransportMode.WIFI) {
            Text("插入 USB-C 数据线可高速导入 RAW 和 MOV。", Modifier.padding(bottom = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GalleryGrid(
    days: List<GalleryDay>,
    grid: LazyGridState,
    images: Map<UInt, Bitmap>,
    selectionOrder: Map<UInt, Int>,
    onSelectDay: (java.time.LocalDate) -> Unit,
    onOpen: (GalleryCell) -> Unit,
    onSelect: (GalleryCell) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = if (maxWidth >= 480.dp) 4 else 3
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns), state = grid,
            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (days.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Text("这个筛选下没有照片或视频", Modifier.padding(16.dp))
            } else item(key = "top_anchor", span = { GridItemSpan(maxLineSpan) }, contentType = "anchor") {
                // Keep index 0 anchored at the top when resolved date sections insert above "待读取".
                Spacer(Modifier.height(1.dp))
            }
            for (day in days) {
                item(key = day.label, span = { GridItemSpan(maxLineSpan) }, contentType = "date") {
                    Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(day.label, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
                        day.date?.let { date -> TextButton(onClick = { onSelectDay(date) }) { Text("选当天") } }
                    }
                }
                items(day.cells, key = { it.handle.toLong() }, contentType = { "media" }) { cell ->
                    MediaTile(
                        cell, images[cell.handle] ?: cell.handles.firstNotNullOfOrNull(images::get),
                        cell.handles.mapNotNull(selectionOrder::get).minOrNull(),
                        onOpen = { onOpen(cell) }, onSelect = { onSelect(cell) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaTile(cell: GalleryCell, bitmap: Bitmap?, ordinal: Int?, onOpen: () -> Unit, onSelect: () -> Unit) {
    val title = cell.media.firstOrNull()?.info?.filename
    val status = when {
        ordinal != null -> "选中，第 $ordinal 项"
        cell.imported -> "已导入"
        cell.downloading -> "传输中"
        else -> ""
    }
    Surface(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(6.dp)).combinedClickable(
            enabled = cell.media.isNotEmpty(), onClick = onOpen, onLongClick = onSelect, onLongClickLabel = "选择文件", role = Role.Button,
        ).semantics { if (status.isNotEmpty()) stateDescription = status },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(Modifier.fillMaxSize()) {
            if (bitmap != null) {
                Image(remember(bitmap) { bitmap.asImageBitmap() }, title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else when {
                cell.failed -> Text("无法读取", Modifier.align(Alignment.Center), style = MaterialTheme.typography.labelSmall)
                title != null -> Text(title, Modifier.align(Alignment.Center).padding(4.dp), style = MaterialTheme.typography.labelSmall)
            }
            if (ordinal != null) {
                GalleryBadge("$ordinal", Modifier.align(Alignment.TopEnd), MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary)
            } else if (cell.imported) {
                GalleryBadge("✓", Modifier.align(Alignment.TopEnd), Color(0xFF166842), Color.White)
            } else if (cell.downloading) {
                GalleryBadge("传输中", Modifier.align(Alignment.TopEnd))
            }
            cell.badge?.let { GalleryBadge(it, Modifier.align(Alignment.BottomEnd)) }
        }
    }
}

@Composable
private fun GalleryBadge(
    label: String,
    modifier: Modifier,
    color: Color = MaterialTheme.colorScheme.surface,
    ink: Color = MaterialTheme.colorScheme.onSurface,
) {
    Surface(modifier.padding(4.dp), shape = RoundedCornerShape(6.dp), color = color, contentColor = ink) {
        Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun SelectionBar(ui: GalleryUiState, onDownload: () -> Unit, onClear: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            .windowInsetsPadding(screenInsets.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)),
        shape = MaterialTheme.shapes.large, tonalElevation = 4.dp, shadowElevation = 4.dp,
    ) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text("已选 ${ui.selected.size} 项", style = MaterialTheme.typography.titleSmall)
                if (ui.selected.isNotEmpty()) Text(
                    if (ui.hasUnknownSelectedSize) "下载前读取原图大小" else formatBytes(ui.knownSelectedBytes),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Button(onClick = onDownload, enabled = ui.selected.isNotEmpty() && !ui.submitting) {
                Text(if (ui.submitting) "正在准备" else "下载到相册")
            }
            TextButton(onClick = onClear) { Text("清空选择") }
        }
    }
}

private val TransportMode.label: String
    get() = if (this == TransportMode.WIFI) "Wi-Fi · JPG" else "USB-C · RAW+JPG+MOV"
