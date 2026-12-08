package com.fujilink.feature.transfers

import android.database.SQLException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import com.fujilink.data.queue.TransferQueueManager
import com.fujilink.data.queue.TransferState
import com.fujilink.feature.ui.UiError
import com.fujilink.feature.ui.UiErrorMapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class TransferGroup(val label: String) { ACTIVE("进行中"), PAUSED("已暂停"), FAILED("失败"), COMPLETED("已完成") }

data class TransferRow(
    val id: String,
    val filename: String,
    val status: JobStatus,
    val bytes: Long,
    val total: Long,
    val updatedAt: Long,
    val publishedUri: String?,
    val error: UiError?,
) {
    val canPause: Boolean get() = status in pausable
    val canRetry: Boolean get() = status == JobStatus.PAUSED || status == JobStatus.FAILED
    val canCancel: Boolean get() = canPause || canRetry
    val progress: Float get() = progressFraction(bytes, total)

    companion object {
        private val pausable = setOf(JobStatus.QUEUED, JobStatus.PREPARING, JobStatus.DOWNLOADING)
    }
}

data class TransfersUiState(
    val groups: Map<TransferGroup, List<TransferRow>> = emptyMap(),
    val bytes: Long = 0L,
    val totalBytes: Long = 0L,
    val complete: Int = 0,
    val total: Int = 0,
    val speed: Double = 0.0,
    val waitingForCamera: Boolean = false,
    val connected: Boolean = false,
    val error: UiError? = null,
) {
    val overallProgress: Float get() = progressFraction(bytes, totalBytes)
}

class TransfersViewModel(
    private val queue: TransferQueueManager,
    private val connection: ConnectionCoordinator? = null,
) : ViewModel() {
    constructor(data: FujiLinkData) : this(data.queue, data.connection)

    private val operationError = MutableStateFlow<UiError?>(null)

    val state = combine(
        queue.progress,
        queue.state,
        operationError,
        connection?.state ?: flowOf(ConnectionState.Disconnected),
    ) { jobs, transfer, error, link ->
        val running = transfer as? TransferState.Running
        val ordered = jobs.sortedWith(compareByDescending<TransferJob> { it.updatedAt }.thenByDescending { it.createdAt })
        val rows = ordered.filterNot { it.status == JobStatus.CANCELLED }.map { job -> job.toRow(transfer) }
        val batchIds = ordered.associate { it.jobId to it.batchId }
        val currentBatch = transfer.batchId()
        val batch = if (currentBatch == null) rows else rows.filter { batchIds[it.id] == currentBatch }
        val connected = link is ConnectionState.Ready
        TransfersUiState(
            groups = rows.groupBy { it.status.group() },
            bytes = batch.sumOf { it.bytes.coerceIn(0, it.total.coerceAtLeast(0)) },
            totalBytes = batch.sumOf { it.total.coerceAtLeast(0) },
            complete = batch.count { it.status == JobStatus.COMPLETED },
            total = batch.size,
            speed = running?.megabytesPerSecond ?: 0.0,
            waitingForCamera = !connected && transfer is TransferState.WaitingReconnect && batch.any { it.canPause },
            connected = connected,
            error = error ?: (transfer as? TransferState.Error)?.failure?.let(UiErrorMapper::map),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TransfersUiState())

    fun pause(id: String) = runAction { queue.pause(id) }
    fun cancel(id: String) = runAction { queue.cancel(id) }
    fun retry(id: String) = runAction { queue.retry(id) }

    fun retryFailed() {
        val failed = state.value.groups[TransferGroup.FAILED].orEmpty()
        runAction { failed.forEach { queue.retry(it.id) } }
    }

    fun pauseActive() {
        val active = state.value.groups[TransferGroup.ACTIVE].orEmpty().filter { it.canPause }
        runAction { active.forEach { queue.pause(it.id) } }
    }

    fun resumePaused() {
        val paused = state.value.groups[TransferGroup.PAUSED].orEmpty()
        runAction { paused.forEach { queue.retry(it.id) } }
    }

    fun cancelUnfinished() {
        val unfinished = state.value.groups.values.flatten().filter { it.canCancel }
        runAction { unfinished.forEach { queue.cancel(it.id) } }
    }

    fun disconnect() {
        viewModelScope.launch { connection?.disconnect() }
    }

    fun refreshPublishedMedia() {
        viewModelScope.launch { queue.reconcilePublishedMedia() }
    }

    private fun runAction(action: suspend () -> Unit) {
        viewModelScope.launch {
            operationError.value = null
            try {
                action()
            } catch (failure: ProtocolFailure) {
                operationError.value = UiErrorMapper.map(failure)
            } catch (_: SQLException) {
                operationError.value = UiErrorMapper.map(ProtocolFailure(FailureReason.STORAGE_IO))
            }
        }
    }

    private fun TransferJob.toRow(transfer: TransferState): TransferRow {
        val running = transfer as? TransferState.Running
        val showError = when (status) {
            JobStatus.PAUSED, JobStatus.FAILED -> true
            JobStatus.QUEUED -> transfer !is TransferState.Preparing && transfer !is TransferState.Running
            else -> false
        }
        return TransferRow(
            jobId, fileName, status,
            when {
                status == JobStatus.COMPLETED -> expectedSize
                running?.jobId == jobId && status == JobStatus.DOWNLOADING -> running.bytes
                else -> bytesTransferred
            },
            expectedSize, updatedAt, publishedUri, if (showError) UiErrorMapper.map(this) else null,
        )
    }

    private fun JobStatus.group(): TransferGroup = when (this) {
        JobStatus.PAUSED -> TransferGroup.PAUSED
        JobStatus.FAILED -> TransferGroup.FAILED
        JobStatus.COMPLETED -> TransferGroup.COMPLETED
        else -> TransferGroup.ACTIVE
    }

    private fun TransferState.batchId(): String? = when (this) {
        is TransferState.Preparing -> batchId
        is TransferState.Running -> batchId
        is TransferState.WaitingReconnect -> batchId
        is TransferState.Paused -> batchId
        is TransferState.Completed -> batchId
        is TransferState.PartialFailed -> batchId
        is TransferState.Cancelled -> batchId
        else -> null
    }
}

private fun progressFraction(bytes: Long, total: Long): Float =
    if (total <= 0) 0f else (bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)
