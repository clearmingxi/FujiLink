package com.fujilink.feature.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fujilink.core.protocol.error.FailureLayer
import java.util.Locale

@Composable
internal fun FailureCard(error: UiError, onAction: (UiErrorAction) -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(error.layer.label, style = MaterialTheme.typography.labelMedium)
            Text(error.title, style = MaterialTheme.typography.titleMedium)
            Text(error.explanation, style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onAction(error.primary) }) { Text(error.primary.label) }
                error.secondary?.let { action -> TextButton(onClick = { onAction(action) }) { Text(action.label) } }
            }
        }
    }
}

private val FailureLayer.label: String
    get() = when (this) {
        FailureLayer.BLE -> "蓝牙连接"
        FailureLayer.WIFI -> "Wi-Fi 入网"
        FailureLayer.TCP_PTP -> "相机通信"
        FailureLayer.STORAGE_MEDIA -> "手机存储与媒体"
    }

internal fun formatBytes(bytes: Long): String = if (bytes < 1_000_000) {
    String.format(Locale.ROOT, "%.1f KB", bytes / 1_000.0)
} else String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

internal fun formatRate(megabytesPerSecond: Double): String = String.format(Locale.ROOT, "%.2f MB/s", megabytesPerSecond)
