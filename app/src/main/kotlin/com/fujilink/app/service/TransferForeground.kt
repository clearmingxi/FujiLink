package com.fujilink.app.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.database.SQLException
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.fujilink.app.R
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import com.fujilink.data.diag.DiagnosticKind
import com.fujilink.data.diag.DiagnosticStage
import com.fujilink.data.queue.TransferState
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal data class TransferNotice(
    @StringRes val title: Int,
    val progress: BatchProgress? = null,
    val canPause: Boolean = false,
    val canCancel: Boolean = false,
)

internal data class BatchProgress(val complete: Int, val total: Int, val percent: Int?, val speed: Double)

internal enum class NotificationAction { PAUSE, CANCEL }

internal class TransferForeground(
    private val context: Context,
    private val scope: CoroutineScope,
    private val data: FujiLinkData,
) {
    private val jobs = data.queue.progress.stateIn(scope, SharingStarted.Eagerly, null)
    val activeCount = jobs.map { current -> current.orEmpty().count { it.status.isActive } }.distinctUntilChanged()
    val notice = combine(data.connection.state, data.queue.state, jobs, ::transferNotice)
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch { notice.map { it != null }.distinctUntilChanged().collect { if (it) startIfNeeded() } }
    }

    fun startIfNeeded() {
        if (notice.value != null) {
            startForegroundSafely(::recordStartFailure) {
                ContextCompat.startForegroundService(context, Intent(context, FujiTransferForegroundService::class.java))
            }
        }
    }

    fun runAction(action: NotificationAction) {
        val current = notice.value ?: return
        if (action == NotificationAction.PAUSE && !current.canPause ||
            action == NotificationAction.CANCEL && !current.canCancel) return
        scope.launch {
            try {
                for (job in data.queue.progress.first()) {
                    when (action) {
                        NotificationAction.PAUSE -> if (job.status in pausable) data.queue.pause(job.jobId)
                        NotificationAction.CANCEL -> if (job.status in cancellable) data.queue.cancel(job.jobId)
                    }
                }
            } catch (failure: ProtocolFailure) {
                record(DiagnosticStage.TRANSFER, failure)
            } catch (_: SQLException) {
                record(DiagnosticStage.TRANSFER, ProtocolFailure(FailureReason.STORAGE_IO))
            }
        }
    }

    fun recordStartFailure(stage: DiagnosticStage) {
        scope.launch { record(stage) }
    }

    private suspend fun record(stage: DiagnosticStage, failure: ProtocolFailure? = null) {
        try {
            data.diagnostics.record(UUID.randomUUID(), stage, DiagnosticKind.FAILED, failure)
        } catch (_: SQLException) {
            // Diagnostic persistence is independent of the connection and transfer queue.
        }
    }
}

internal fun startForegroundSafely(onFailure: (DiagnosticStage) -> Unit, start: () -> Unit): Boolean = try {
    start()
    true
} catch (_: ForegroundServiceStartNotAllowedException) {
    onFailure(DiagnosticStage.FOREGROUND_START_BLOCKED)
    false
} catch (_: SecurityException) {
    onFailure(DiagnosticStage.FOREGROUND_PERMISSION_DENIED)
    false
}

internal fun transferNotice(link: ConnectionState, transfer: TransferState, jobs: List<TransferJob>?): TransferNotice? {
    val batchId = when (transfer) {
        is TransferState.Preparing -> transfer.batchId
        is TransferState.Running -> transfer.batchId
        is TransferState.WaitingReconnect -> transfer.batchId
        else -> null
    }
    val batch = jobs.orEmpty().filter { it.batchId == batchId && it.status != JobStatus.CANCELLED }
    val waiting = transfer is TransferState.WaitingReconnect && (jobs == null || batch.any { it.status.isActive })
    val transferring = transfer is TransferState.Preparing || transfer is TransferState.Running || waiting
    val title = when {
        waiting || link is ConnectionState.Recovering -> R.string.notification_reconnecting
        transfer is TransferState.Running -> R.string.notification_running
        transfer is TransferState.Preparing -> R.string.notification_preparing
        else -> when (link) {
            ConnectionState.Disconnected, ConnectionState.UsbAttached, is ConnectionState.Error -> return null
            is ConnectionState.Ready -> when (link.mode) {
                TransportMode.WIFI -> R.string.notification_connected_wifi
                TransportMode.USB -> R.string.notification_connected_usb
            }
            else -> R.string.notification_connecting
        }
    }
    val progress = if (transferring && batch.isNotEmpty()) {
        val running = transfer as? TransferState.Running
        val totalBytes = batch.sumOf { it.expectedSize.coerceAtLeast(0L) }
        val bytes = batch.sumOf { job ->
            val completed = when {
                job.status == JobStatus.COMPLETED -> job.expectedSize
                job.jobId == running?.jobId && job.status == JobStatus.DOWNLOADING -> running.bytes
                else -> job.bytesTransferred
            }
            completed.coerceIn(0L, job.expectedSize.coerceAtLeast(0L))
        }
        BatchProgress(batch.count { it.status == JobStatus.COMPLETED }, batch.size,
            if (totalBytes > 0) (100 * bytes.toDouble() / totalBytes).toInt() else null,
            running?.megabytesPerSecond ?: 0.0)
    } else null
    return TransferNotice(title, progress, jobs.orEmpty().any { it.status in pausable },
        jobs.orEmpty().any { it.status in cancellable })
}

private val pausable = setOf(JobStatus.QUEUED, JobStatus.PREPARING, JobStatus.DOWNLOADING)
private val cancellable = pausable + setOf(JobStatus.PAUSED, JobStatus.FAILED)
private val JobStatus.isActive get() = this in pausable || this == JobStatus.VERIFYING
