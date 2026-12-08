package com.fujilink.feature.settings

import android.database.SQLException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.FujiLinkData
import com.fujilink.data.diag.RedactedDiagnosticLogger
import com.fujilink.feature.ui.UiError
import com.fujilink.feature.ui.UiErrorMapper
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface DiagnosticPreview {
    data object Closed : DiagnosticPreview
    data object Loading : DiagnosticPreview
    data class Ready(val jsonl: String) : DiagnosticPreview
    data class Failed(val error: UiError) : DiagnosticPreview
}

class SettingsViewModel(private val diagnostics: RedactedDiagnosticLogger) : ViewModel() {
    constructor(data: FujiLinkData) : this(data.diagnostics)

    private val preview = MutableStateFlow<DiagnosticPreview>(DiagnosticPreview.Closed)
    private var loadJob: Job? = null
    val diagnosticPreview = preview.asStateFlow()

    fun openDiagnostics() {
        if (preview.value == DiagnosticPreview.Loading) return
        preview.value = DiagnosticPreview.Loading
        loadJob = viewModelScope.launch {
            val result = try {
                val output = ByteArrayOutputStream()
                diagnostics.exportJsonl(output)
                DiagnosticPreview.Ready(output.toString(Charsets.UTF_8.name()))
            } catch (_: SQLException) {
                storageFailure()
            } catch (_: IOException) {
                storageFailure()
            }
            preview.compareAndSet(DiagnosticPreview.Loading, result)
        }
    }

    fun closeDiagnostics() {
        loadJob?.cancel()
        preview.value = DiagnosticPreview.Closed
    }

    private fun storageFailure() = DiagnosticPreview.Failed(UiErrorMapper.map(ProtocolFailure(FailureReason.STORAGE_IO)))
}
