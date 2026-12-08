package com.fujilink.feature.transfers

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
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujilink.data.db.JobStatus
import com.fujilink.feature.ui.FailureCard
import com.fujilink.feature.ui.UiErrorAction
import com.fujilink.feature.ui.formatBytes
import com.fujilink.feature.ui.formatRate
import com.fujilink.feature.ui.screenInsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransfersScreen(
    viewModel: TransfersViewModel,
    onViewPublished: (publishedUri: String) -> Unit,
    onShare: (publishedUri: String) -> Unit,
    onErrorAction: (UiErrorAction) -> Unit,
    modifier: Modifier = Modifier,
    onDisconnect: () -> Unit = viewModel::disconnect,
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    var confirmCancel by remember { mutableStateOf(false) }
    LaunchedEffect(viewModel) { viewModel.refreshPublishedMedia() }
    Scaffold(
        modifier = modifier,
        contentWindowInsets = screenInsets,
        topBar = {
            TopAppBar(
                title = { Text("传输中心") },
                actions = {
                    if (ui.connected) TextButton(onClick = onDisconnect) { Text("断开连接") }
                },
            )
        },
    ) { insets ->
        LazyColumn(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                TransferSummary(ui, viewModel::pauseActive, viewModel::resumePaused, viewModel::retryFailed) { confirmCancel = true }
            }
            if (ui.waitingForCamera) item {
                Card {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text("正在等待原相机连接。重连后将从断点继续。")
                        TextButton(onClick = { onErrorAction(UiErrorAction.RECONNECT) }) { Text("去连接相机") }
                    }
                }
            }
            ui.error?.let { error -> item { FailureCard(error, onErrorAction) } }
            for (group in TransferGroup.entries) {
                val rows = ui.groups[group].orEmpty()
                if (rows.isEmpty()) continue
                item(key = group.name) { Text("${group.label} · ${rows.size}", style = MaterialTheme.typography.titleMedium) }
                items(rows, key = TransferRow::id) { row ->
                    TransferJobCard(row, onPause = { viewModel.pause(row.id) }, onCancel = { viewModel.cancel(row.id) },
                        onRetry = { viewModel.retry(row.id) }, onViewPublished = onViewPublished, onShare = onShare,
                        onErrorAction = { action ->
                            if (row.canRetry && (action == UiErrorAction.RESUME || action == UiErrorAction.RETRY)) viewModel.retry(row.id)
                            else onErrorAction(action)
                        },
                    )
                }
            }
            if (ui.groups.isEmpty()) item { Text("尚无传输任务", style = MaterialTheme.typography.bodyMedium) }
        }
    }
    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text("取消未完成的传输？") },
            text = { Text("取消会清除这些任务已下载的断点数据。") },
            confirmButton = { TextButton(onClick = {
                confirmCancel = false
                viewModel.cancelUnfinished()
            }) { Text("全部取消") } },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text("返回") } },
        )
    }
}

@Composable
private fun TransferSummary(ui: TransfersUiState, pause: () -> Unit, resume: () -> Unit, retry: () -> Unit, cancel: () -> Unit) {
    Card(colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${ui.complete} / ${ui.total} 项已完成", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(formatRate(ui.speed), style = MaterialTheme.typography.titleMedium)
            }
            LinearProgressIndicator(progress = { ui.overallProgress }, modifier = Modifier.fillMaxWidth())
            if (ui.totalBytes > 0) Text("${formatBytes(ui.bytes)} / ${formatBytes(ui.totalBytes)}", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (ui.groups[TransferGroup.ACTIVE].orEmpty().any { it.canPause }) TextButton(onClick = pause) { Text("暂停全部") }
                if (ui.groups[TransferGroup.PAUSED].orEmpty().isNotEmpty()) TextButton(onClick = resume) { Text("继续暂停项") }
                if (ui.groups[TransferGroup.FAILED].orEmpty().isNotEmpty()) TextButton(onClick = retry) { Text("重试全部失败项") }
                if (ui.groups.values.any { group -> group.any { it.canCancel } }) TextButton(onClick = cancel) { Text("全部取消") }
            }
        }
    }
}

@Composable
private fun TransferJobCard(
    row: TransferRow,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onViewPublished: (String) -> Unit,
    onShare: (String) -> Unit,
    onErrorAction: (UiErrorAction) -> Unit,
) {
    Card {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(row.filename, style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(row.status.label, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                Text(
                    formatTransferTimestamp(row.updatedAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(progress = { row.progress }, modifier = Modifier.fillMaxWidth())
            if (row.total > 0) Text("${formatBytes(row.bytes)} / ${formatBytes(row.total)}", style = MaterialTheme.typography.bodySmall)
            row.error?.let { FailureCard(it, onErrorAction) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (row.canPause) TextButton(onClick = onPause) { Text("暂停") }
                if (row.canRetry) TextButton(onClick = onRetry) { Text(if (row.status == JobStatus.PAUSED) "继续" else "重试") }
                if (row.canCancel) TextButton(onClick = onCancel) { Text("取消") }
                if (row.status == JobStatus.COMPLETED) row.publishedUri?.let { uri ->
                    TextButton(onClick = { onViewPublished(uri) }) { Text("查看") }
                    TextButton(onClick = { onShare(uri) }) { Text("系统分享") }
                }
            }
        }
    }
}

private val JobStatus.label: String
    get() = when (this) {
        JobStatus.QUEUED -> "等待相机或队列"
        JobStatus.PREPARING -> "正在确认原图信息"
        JobStatus.DOWNLOADING -> "正在下载"
        JobStatus.VERIFYING -> "正在校验并保存"
        JobStatus.COMPLETED -> "已保存到手机"
        JobStatus.PAUSED -> "断点已保留"
        JobStatus.FAILED -> "传输失败"
        JobStatus.CANCELLED -> "已取消"
    }

private val TRANSFER_TIME_FORMAT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

internal fun formatTransferTimestamp(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
    Instant.ofEpochMilli(epochMs).atZone(zoneId).format(TRANSFER_TIME_FORMAT)
