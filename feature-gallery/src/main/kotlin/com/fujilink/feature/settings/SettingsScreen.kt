package com.fujilink.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujilink.feature.ui.FailureCard
import com.fujilink.feature.ui.screenInsets

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onExportDiagnostics: (jsonl: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val preview by viewModel.diagnosticPreview.collectAsStateWithLifecycle()
    var batteryExpanded by rememberSaveable { mutableStateOf(false) }
    Scaffold(modifier = modifier, contentWindowInsets = screenInsets, topBar = { TopAppBar(title = { Text("设置") }) }) { insets ->
        LazyColumn(
            Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SettingsPanel("保存位置") {
                    Text("JPG 保存到 Pictures/FujiLink，MOV 保存到 Movies/FujiLink。")
                    Text("RAF 优先保存到系统相册的 Pictures/FujiLink。系统相册无法接收时，原片会保存到 Downloads/FujiLink。")
                }
            }
            item {
                SettingsPanel("后台传输与省电") {
                    TextButton(onClick = { batteryExpanded = !batteryExpanded }) {
                        Text(if (batteryExpanded) "收起系统设置指南" else "查看各系统的省电设置指南")
                    }
                    if (batteryExpanded) RomBatteryGuide()
                }
            }
            item {
                SettingsPanel("连接诊断") {
                    Text("日志记录连接阶段、耗时和错误类型。可在导出前检查脱敏后的全文。")
                    Button(onClick = viewModel::openDiagnostics) { Text("预览诊断日志") }
                }
            }
            item {
                SettingsPanel("关于 FujiLink") {
                    Text("FujiLink 是独立开发的非官方富士相机图传工具。相机媒体访问采用只读协议，导入的文件保存在本机。")
                    Text("FujiLink 项目采用 MIT 许可证。可使用、修改和分发代码，副本应保留原版权和许可声明。")
                }
            }
        }
    }
    if (preview != DiagnosticPreview.Closed) {
        DiagnosticPreviewSheet(preview, viewModel::closeDiagnostics, viewModel::openDiagnostics, onExportDiagnostics)
    }
}

@Composable
private fun SettingsPanel(title: String, content: @Composable () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun RomBatteryGuide() {
    Text("如果锁屏后传输经常中断，可检查系统对 FujiLink 的后台电量限制。菜单名称会随机型和系统版本变化。",
        style = MaterialTheme.typography.bodyMedium)
    val guides = listOf(
        "ColorOS" to "在应用耗电管理中找到 FujiLink，检查是否允许后台活动。",
        "HyperOS" to "在应用信息的省电策略中，检查 FujiLink 是否被限制后台运行。",
        "OriginOS" to "在电池的后台耗电管理中，检查 FujiLink 的后台运行选项。",
        "HarmonyOS" to "在支持 Android 应用的版本上，检查应用启动管理中的后台活动选项。",
    )
    for ((rom, guide) in guides) {
        Text(rom, style = MaterialTheme.typography.titleSmall)
        Text(guide, style = MaterialTheme.typography.bodyMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosticPreviewSheet(
    preview: DiagnosticPreview,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onExport: (String) -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.82f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("脱敏诊断日志全文", style = MaterialTheme.typography.titleLarge)
            when (preview) {
                DiagnosticPreview.Closed -> Unit
                DiagnosticPreview.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is DiagnosticPreview.Failed -> FailureCard(preview.error.copy(secondary = null), { onRetry() })
                is DiagnosticPreview.Ready -> {
                    if (preview.jsonl.isEmpty()) {
                        Text("暂无诊断记录", Modifier.weight(1f))
                    } else {
                        val lines = remember(preview.jsonl) { preview.jsonl.trimEnd('\n').lines() }
                        SelectionContainer(Modifier.weight(1f)) {
                            LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(lines) { line -> Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace) }
                            }
                        }
                    }
                    Button(onClick = { onExport(preview.jsonl) }, enabled = preview.jsonl.isNotEmpty()) { Text("导出 .jsonl") }
                }
            }
        }
    }
}
