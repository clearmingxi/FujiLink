package com.fujilink.feature.viewer

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.feature.ui.FailureCard
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.ui.formatBytes
import com.fujilink.feature.ui.screenInsets
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoViewerScreen(
    viewModel: ViewerViewModel,
    onBack: () -> Unit,
    onShare: (publishedUri: String) -> Unit,
    onErrorAction: (UiErrorAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val pager = rememberPagerState(initialPage = viewModel.initialPage) { viewModel.pageCount }
    val scope = rememberCoroutineScope()
    var zoom by remember(ui.page) { mutableFloatStateOf(1f) }
    LaunchedEffect(pager, viewModel) { snapshotFlow { pager.settledPage }.collect(viewModel::showPage) }

    Scaffold(
        modifier = modifier,
        contentWindowInsets = screenInsets,
        topBar = {
            TopAppBar(
                title = { Text("${pager.currentPage + 1} / ${viewModel.pageCount}", style = MaterialTheme.typography.titleMedium) },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)) {
            HorizontalPager(
                state = pager, userScrollEnabled = zoom <= 1f,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) { page ->
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                    if (ui.page == page) {
                        if (ui.info?.kind == MediaKind.MOV && ui.image == null && !ui.loading && ui.error == null) {
                            VideoPreviewUnavailable(ui.info?.filename, ui.publishedUri != null)
                        } else {
                            ZoomablePreview(ui.image, ui.info?.filename, zoom, onZoom = { zoom = it })
                        }
                    }
                }
            }
            if (ui.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            ViewerActions(
                ui,
                onSelectVariant = { variant -> scope.launch { pager.scrollToPage(variant.pageIndex) } },
                onDownload = viewModel::enqueueCurrent,
                onDownloadPair = viewModel::enqueuePair,
                onShare = onShare,
            ) { action ->
                when (action) {
                    UiErrorAction.RETRY -> viewModel.retryPreview()
                    UiErrorAction.DOWNLOAD -> viewModel.enqueueCurrent()
                    else -> onErrorAction(action)
                }
            }
        }
    }
}

@Composable
private fun ViewerActions(
    ui: ViewerUiState,
    onSelectVariant: (ViewerVariant) -> Unit,
    onDownload: () -> Unit,
    onDownloadPair: () -> Unit,
    onShare: (String) -> Unit,
    onErrorAction: (UiErrorAction) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (ui.variants.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (variant in ui.variants) {
                    FilterChip(
                        selected = variant.selected,
                        onClick = { onSelectVariant(variant) },
                        label = { Text(if (variant.imported) "${variant.label} · 已导入" else variant.label) },
                    )
                }
            }
        }
        ui.info?.let { info ->
            Text(info.filename, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val details = buildList {
                    info.kind?.let { add(it.displayLabel) }
                    ui.image?.bitmap?.let { add("${it.width} × ${it.height}") }
                    ui.knownFileSize?.let { add(formatBytes(it)) }
                }
                if (details.isNotEmpty()) Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                Text(if (ui.imported) "已导入" else "未导入", style = MaterialTheme.typography.labelMedium)
            }
            if (info.kind == MediaKind.MOV) Text("下载视频后可在系统相册中播放。", style = MaterialTheme.typography.bodySmall)
        }
        ui.error?.let { FailureCard(it, onErrorAction) }
        ui.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onDownload, enabled = ui.canDownload && !ui.submitting) {
                Text(if (ui.submitting) "正在准备" else downloadActionLabel(ui.info?.kind))
            }
            if (ui.variants.size > 1) {
                OutlinedButton(onClick = onDownloadPair, enabled = ui.canDownload && !ui.submitting) {
                    Text("同时下 R+J")
                }
            }
            OutlinedButton(onClick = { ui.publishedUri?.let(onShare) }, enabled = ui.publishedUri != null) {
                Text("系统分享")
            }
        }
    }
}

private fun downloadActionLabel(kind: MediaKind?): String = when (kind) {
    MediaKind.JPG -> "下载 JPG"
    MediaKind.RAF -> "下载 RAW"
    MediaKind.MOV -> "下载视频"
    null -> "下载原图"
}

@Composable
private fun VideoPreviewUnavailable(filename: String?, alreadySaved: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(filename.orEmpty(), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(8.dp))
        Text("相机端暂不支持直接提取或播放该视频预览", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            if (alreadySaved) "视频已保存到手机，可点击下方「系统分享」或打开系统相册播放。"
            else "点击下方「下载视频」保存到手机后即可在系统相册中播放。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ZoomablePreview(image: ViewerImage?, name: String?, zoom: Float, onZoom: (Float) -> Unit) {
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    var translation by remember { mutableStateOf(Offset.Zero) }
    var actualSize by remember { mutableStateOf(false) }

    val bitmap = image?.bitmap
    val fitScale = if (bitmap == null || viewport == IntSize.Zero) 1f
    else minOf(viewport.width.toFloat() / bitmap.width, viewport.height.toFloat() / bitmap.height)
    val fitted = bitmap?.let { Size(it.width * fitScale, it.height * fitScale) } ?: Size.Zero
    val pixelZoom = (1f / fitScale).coerceIn(1f, MAX_ZOOM)
    val currentZoom by rememberUpdatedState(zoom)
    val setZoom by rememberUpdatedState(onZoom)

    val transform = rememberTransformableState { zoomChange, panChange, _ ->
        actualSize = false
        val next = (zoom * zoomChange).coerceIn(1f, MAX_ZOOM)
        translation = clampPan(translation * (next / zoom) + panChange, fitted, viewport, next)
        onZoom(next)
    }
    LaunchedEffect(fitted, viewport, pixelZoom) {
        val next = if (actualSize) pixelZoom else zoom
        translation = clampPan(translation * (next / zoom), fitted, viewport, next)
        if (actualSize) onZoom(next)
    }

    Box(
        Modifier.fillMaxSize().clipToBounds().onSizeChanged { viewport = it }
            .transformable(transform, canPan = { zoom > 1f }, lockRotationOnZoomPan = true)
            .pointerInput(pixelZoom, fitted, viewport) {
                detectTapGestures(onDoubleTap = { tap ->
                    if (actualSize || currentZoom > 1f) {
                        actualSize = false
                        translation = Offset.Zero
                        setZoom(1f)
                    } else {
                        actualSize = true
                        val center = Offset(viewport.width / 2f, viewport.height / 2f)
                        translation = clampPan((center - tap) * (pixelZoom - 1f), fitted, viewport, pixelZoom)
                        setZoom(pixelZoom)
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Crossfade(image, animationSpec = tween(140), label = "preview") { frame ->
            if (frame != null) {
                Image(
                    remember(frame.bitmap) { frame.bitmap.asImageBitmap() }, name,
                    modifier = Modifier.fillMaxSize().graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = translation.x
                        translationY = translation.y
                    },
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}

private fun clampPan(pan: Offset, fitted: Size, viewport: IntSize, scale: Float): Offset {
    val x = ((fitted.width * scale - viewport.width) / 2f).coerceAtLeast(0f)
    val y = ((fitted.height * scale - viewport.height) / 2f).coerceAtLeast(0f)
    return Offset(pan.x.coerceIn(-x, x), pan.y.coerceIn(-y, y))
}

private const val MAX_ZOOM = 12f
