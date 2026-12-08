package com.fujilink.data.queue

import androidx.room.withTransaction
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.ptp.FujiWifiSession
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.core.protocol.transfer.PartFileTransfer
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.ReadyCamera
import com.fujilink.data.coordinator.SessionPriority
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.coordinator.breaksSession
import com.fujilink.data.db.FujiLinkDatabase
import com.fujilink.data.db.ImportedMedia
import com.fujilink.data.db.JobStatus
import com.fujilink.data.db.TransferJob
import com.fujilink.data.dedup.FiveFieldDedupEngine
import com.fujilink.data.diag.DiagnosticKind
import com.fujilink.data.diag.DiagnosticStage
import com.fujilink.data.diag.RedactedDiagnosticLogger
import com.fujilink.data.storage.MediaPublisher
import com.fujilink.data.storage.PublicationJournal
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface TransferState {
    data object Idle : TransferState
    data class Preparing(val batchId: String) : TransferState
    data class Running(
        val batchId: String,
        val jobId: String,
        val bytes: Long,
        val totalBytes: Long,
        val megabytesPerSecond: Double,
    ) : TransferState
    data class WaitingReconnect(val batchId: String) : TransferState
    data class Paused(val batchId: String) : TransferState
    data class Completed(val batchId: String) : TransferState
    data class PartialFailed(val batchId: String) : TransferState
    data class Cancelled(val batchId: String) : TransferState
    data class Error(val failure: ProtocolFailure) : TransferState
}

data class EnqueueResult(val batchId: String, val jobIds: List<String>, val duplicates: Int)

/** One durable queue per application process. Commands borrow the coordinator's current session. */
class TransferQueueManager(
    scope: CoroutineScope,
    private val database: FujiLinkDatabase,
    private val coordinator: ConnectionCoordinator,
    private val partDirectory: File,
    private val publisher: MediaPublisher,
    private val transferResources: (TransportMode) -> Closeable? = { null },
    private val diagnostics: RedactedDiagnosticLogger? = null,
    workerContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val jobs = database.transferJobs()
    private val history = database.importHistory()
    private val dedup = FiveFieldDedupEngine()
    private val partTransfer = PartFileTransfer()
    private val batches = Mutex()
    private val mutations = Mutex()
    private val reconciling = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val initialized = CompletableDeferred<Unit>()
    private val mutableState = MutableStateFlow<TransferState>(TransferState.Idle)
    private var activeJobId: String? = null
    private var staged: PreparedBatch? = null

    val state = mutableState.asStateFlow()
    val progress = jobs.observe()

    fun observeImportedMedia(cameraKey: String) = history.observeImportedMedia(cameraKey)

    init {
        scope.launch { coordinator.active.collect { wake.trySend(Unit) } }
        scope.launch(workerContext) {
            try {
                jobs.recoverInterrupted(now())
                for (job in jobs.terminal()) purge(job)
                initialized.complete(Unit)
                scope.launch(workerContext) { reconcilePublishedMedia() }
                wake.trySend(Unit)
                var failedSession: ReadyCamera? = null
                for (signal in wake) {
                    (mutableState.value as? TransferState.WaitingReconnect)?.let { waiting ->
                        val batch = jobs.forBatch(waiting.batchId)
                        if (batch.none { it.status in IN_FLIGHT || it.status == JobStatus.QUEUED }) {
                            mutableState.value = when {
                                batch.any { it.status == JobStatus.PAUSED } -> TransferState.Paused(waiting.batchId)
                                batch.any { it.status == JobStatus.FAILED } -> TransferState.PartialFailed(waiting.batchId)
                                batch.isNotEmpty() && batch.all { it.status == JobStatus.CANCELLED } -> TransferState.Cancelled(waiting.batchId)
                                else -> TransferState.Idle
                            }
                        }
                    }
                    while (true) {
                        val camera = coordinator.active.value ?: break
                        if (camera === failedSession || camera.broken.isCompleted) break
                        val result = batches.withLock {
                            if (coordinator.active.value !== camera || camera.broken.isCompleted) return@withLock null
                            val queued = jobs.queued(camera.state.cameraKey, camera.state.mode)
                            val batchId = queued.firstOrNull()?.batchId ?: return@withLock null
                            runBatch(camera, queued.filter { it.batchId == batchId })
                        } ?: break
                        if (!result) {
                            failedSession = camera
                            break
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                initialized.cancel(cancelled)
                throw cancelled
            } catch (_: android.database.SQLException) {
                val failure = ProtocolFailure(FailureReason.STORAGE_IO)
                initialized.completeExceptionally(failure)
                mutableState.value = TransferState.Error(failure)
            }
        }
    }

    /** Resolves original identities before inserting any jobs so every durable row can safely remap. */
    suspend fun enqueue(session: ConnectionState.Ready, selectedHandles: Collection<UInt>): EnqueueResult {
        initialized.await()
        return batches.withLock {
            val camera = coordinator.requireCamera(session)
            val selection = selectedHandles.distinct()
            val batchId = UUID.randomUUID().toString()
            if (selection.isEmpty()) return@withLock EnqueueResult(batchId, emptyList(), 0)
            if (!camera.handles.toHashSet().containsAll(selection)) throw ProtocolFailure(FailureReason.SOURCE_CHANGED)
            camera.arbiter.duringTransferBatch {
                if (session.mode == TransportMode.WIFI) staged = null
                val originals = originalInfo(camera, selection)
                val created = now()
                val verified = originals.values.map { original ->
                    val identity = dedup.identify(session.cameraKey, original) { length ->
                        readPrefix(camera, original.handle, length)
                    }
                    val jobId = UUID.randomUUID().toString()
                    TransferJob(
                        jobId = jobId,
                        batchId = batchId,
                        cameraKey = session.cameraKey,
                        transportMode = session.mode,
                        sessionHandle = original.handle.toLong(),
                        storageId = identity.storageId,
                        fileName = identity.fileName,
                        formatCode = original.format,
                        expectedSize = identity.fileSize,
                        captureTime = original.captureDate,
                        captureTimeOrPrefixHash = identity.captureTimeOrPrefixHash,
                        dedupFingerprint = dedup.fingerprint(identity),
                        partFilePath = partFile(jobId).path,
                        createdAt = created,
                    ) to original
                }
                val stale = verified.mapNotNull { (job, _) -> history.find(job.dedupFingerprint) }
                    .filter { !publisher.exists(it.publishedUri) }
                    .map { it.dedupFingerprint }
                    .toSet()
                val inserted = database.withTransaction {
                    buildMap {
                        for (fingerprint in stale) {
                            history.delete(fingerprint)
                            jobs.deleteCompleted(fingerprint)
                        }
                        for ((job, original) in verified) {
                            if (history.find(job.dedupFingerprint) != null || jobs.isOutstanding(job.dedupFingerprint)) continue
                            jobs.insert(job)
                            put(job.jobId, original)
                        }
                    }
                }
                // The last original-size refresh is reusable only in this same live session.
                if (inserted.isNotEmpty()) {
                    staged = PreparedBatch(camera, camera.catalogRevision, batchId, inserted)
                    wake.trySend(Unit)
                }
                EnqueueResult(batchId, inserted.keys.toList(), verified.size - inserted.size)
            }
        }
    }

    suspend fun pause(jobId: String): Boolean {
        initialized.await()
        return (mutate(jobId, PAUSABLE) { it.copy(status = JobStatus.PAUSED) } != null).also {
            if (it) wake.trySend(Unit)
        }
    }

    /** Removes stale import history and completed jobs whose published MediaStore target was deleted externally. */
    suspend fun reconcilePublishedMedia() {
        initialized.await()
        reconciling.withLock {
            val historyRows = try {
                history.all()
            } catch (_: android.database.SQLException) {
                return
            }
            val completedRows = try {
                jobs.completed()
            } catch (_: android.database.SQLException) {
                return
            }
            val checked = HashMap<String, Boolean>()
            suspend fun isAlive(uri: String): Boolean = checked.getOrPut(uri) { publisher.exists(uri) }
            val missingFingerprints = historyRows.filter { !isAlive(it.publishedUri) }.map { it.dedupFingerprint }
            val missingJobIds = completedRows.filter { job ->
                val uri = job.publishedUri
                uri != null && !isAlive(uri)
            }.map { it.jobId }
            if (missingFingerprints.isEmpty() && missingJobIds.isEmpty()) return
            try {
                database.withTransaction {
                    for (fingerprint in missingFingerprints) history.delete(fingerprint)
                    for (jobId in missingJobIds) jobs.delete(jobId)
                }
            } catch (_: android.database.SQLException) {
                // Best-effort cache cleanup; enqueue() also checks per item before deduplicating.
            }
        }
    }

    suspend fun cancel(jobId: String): Boolean {
        initialized.await()
        val cleanup = mutations.withLock {
            val job = jobs.find(jobId)?.takeIf { it.status in CANCELLABLE } ?: return false
            jobs.update(job.copy(status = JobStatus.CANCELLED, updatedAt = now()))
            job.takeIf { activeJobId != jobId }
        }
        cleanup?.let { purge(it) }
        wake.trySend(Unit)
        return true
    }

    suspend fun retry(jobId: String): Boolean {
        initialized.await()
        val changed = mutate(jobId, RETRYABLE) {
            it.copy(status = JobStatus.QUEUED, retryCount = it.retryCount + 1, errorLayer = null, errorCode = null, errorDetail = null)
        } != null
        if (changed) wake.trySend(Unit)
        return changed
    }

    private suspend fun runBatch(camera: ReadyCamera, queued: List<TransferJob>): Boolean {
        val batchId = queued.first().batchId
        val preparing = queued.mapNotNull { job ->
            mutate(job.jobId, QUEUED) {
                it.copy(status = JobStatus.PREPARING, errorLayer = null, errorCode = null, errorDetail = null)
            }
        }
        if (preparing.isEmpty()) return true
        mutableState.value = TransferState.Preparing(batchId)
        try {
            camera.arbiter.duringTransferBatch {
                transferResources(camera.state.mode).use {
                    val prepared = staged
                    staged = null
                    val bound = if (prepared?.camera === camera && prepared.revision == camera.catalogRevision &&
                        prepared.batchId == batchId &&
                        preparing.all { it.jobId in prepared.objects }
                    ) prepared.objects else remap(camera, preparing)
                    for (job in preparing) {
                        val original = bound[job.jobId]
                        if (original == null) fail(job, ProtocolFailure(FailureReason.SOURCE_CHANGED))
                        else download(camera, job, original)
                    }
                }
            }
        } catch (failure: ProtocolFailure) {
            report(camera, DiagnosticStage.TRANSFER, DiagnosticKind.FAILED, failure)
            if (failure.breaksSession && (camera.broken.isCompleted || coordinator.active.value !== camera)) {
                for (job in preparing) {
                    mutate(job.jobId, IN_FLIGHT) {
                        it.withFailure(failure, JobStatus.QUEUED).copy(retryCount = it.retryCount + 1)
                    }
                }
                mutableState.value = TransferState.WaitingReconnect(batchId)
                return false
            }
            for (job in preparing) fail(job, failure)
        }
        val statuses = queued.mapNotNull { jobs.find(it.jobId)?.status }.toSet()
        mutableState.value = when {
            JobStatus.QUEUED in statuses -> TransferState.Preparing(batchId)
            JobStatus.PAUSED in statuses -> TransferState.Paused(batchId)
            JobStatus.FAILED in statuses -> TransferState.PartialFailed(batchId)
            statuses == setOf(JobStatus.CANCELLED) -> TransferState.Cancelled(batchId)
            else -> TransferState.Completed(batchId)
        }
        return true
    }

    private suspend fun remap(camera: ReadyCamera, preparing: List<TransferJob>): Map<String, PtpObjectInfo> {
        val byName = preparing.groupBy { it.fileName }
        val candidates = mutableListOf<PtpObjectInfo>()
        for (handle in camera.handles) {
            val candidate = camera.run(SessionPriority.TRANSFER_CHUNK) { describe(handle) }
            val jobsWithName = byName[candidate.filename].orEmpty()
            if (jobsWithName.any { dedup.candidate(it, candidate, realSize = camera.state.mode == TransportMode.USB) }) {
                candidates += candidate
            }
        }
        val originals = if (camera.state.mode == TransportMode.WIFI) {
            originalInfo(camera, candidates.map { it.handle }).values
        } else candidates
        val byOriginalName = originals.groupBy { it.filename }
        return buildMap {
            for (job in preparing) {
                val original = dedup.remap(job, byOriginalName[job.fileName].orEmpty()) { handle, length ->
                    readPrefix(camera, handle, length)
                }
                if (original != null) put(job.jobId, original)
            }
        }
    }

    private suspend fun originalInfo(camera: ReadyCamera, selection: List<UInt>): Map<UInt, PtpObjectInfo> =
        if (camera.state.mode == TransportMode.WIFI) {
            camera.run(SessionPriority.TRANSFER_CHUNK) { (this as FujiWifiSession).startOriginalReads(selection) }
        } else {
            selection.associateWith { handle ->
                camera.run(SessionPriority.TRANSFER_CHUNK) { describe(handle) }.also {
                    if (it.isFolder || it.kind == null) throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)
                }
            }
        }

    private suspend fun readPrefix(camera: ReadyCamera, handle: UInt, length: Int): ByteArray =
        camera.run(SessionPriority.TRANSFER_CHUNK) { readPartial(handle, 0, length).bytes }

    private suspend fun download(camera: ReadyCamera, job: TransferJob, original: PtpObjectInfo) {
        val running = mutations.withLock {
            val current = jobs.find(job.jobId)?.takeIf { it.status == JobStatus.PREPARING } ?: return
            current.copy(
                sessionHandle = original.handle.toLong(), status = JobStatus.DOWNLOADING,
                errorLayer = null, errorCode = null, errorDetail = null, updatedAt = now(),
            ).also {
                jobs.update(it)
                activeJobId = it.jobId
            }
        }
        val file = partFile(running.jobId)
        val chunkBytes = if (running.transportMode == TransportMode.WIFI) CameraCapabilityProfile.WIFI_CHUNK_BYTES
        else CameraCapabilityProfile.USB_CHUNK_BYTES
        var stage = DiagnosticStage.TRANSFER
        var started = TimeSource.Monotonic.markNow()
        try {
            report(camera, stage, DiagnosticKind.STARTED)
            reconcile(file, running.bytesTransferred)
            val kind = original.kind ?: throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)
            val part = partTransfer.receive(
                file, kind, running.expectedSize, chunkBytes,
                onProgress = { progress ->
                    val checkpoint = aligned(progress.bytesCommitted)
                    val current = mutate(job.jobId, CHECKPOINTABLE) { it.copy(bytesTransferred = checkpoint) }
                    if (current?.status != JobStatus.DOWNLOADING) throw JobStopped()
                    mutableState.value = TransferState.Running(
                        job.batchId, job.jobId, progress.bytesCommitted, progress.totalBytes,
                        progress.bytesPerSecond / 1_000_000.0,
                    )
                },
                read = { offset, length ->
                    if (jobs.find(job.jobId)?.status != JobStatus.DOWNLOADING) throw JobStopped()
                    camera.run(SessionPriority.TRANSFER_CHUNK) { readPartial(original.handle, offset, length) }
                },
            )
            val verifying = mutate(job.jobId, DOWNLOADING) { it.copy(status = JobStatus.VERIFYING) } ?: return
            report(camera, stage, DiagnosticKind.SUCCEEDED, started = started)
            stage = DiagnosticStage.PUBLISH
            started = TimeSource.Monotonic.markNow()
            report(camera, stage, DiagnosticKind.STARTED)
            val uri = publisher.publish(part, job.fileName, kind, PublicationJournal(verifying.pendingUri) { pending ->
                mutate(job.jobId, VERIFYING) { it.copy(pendingUri = pending) }
            })
            withContext(NonCancellable) {
                mutations.withLock {
                    database.withTransaction {
                        val commitTime = now()
                        history.record(ImportedMedia(
                            job.cameraKey, job.storageId, job.fileName, job.expectedSize, job.captureTime,
                            job.captureTimeOrPrefixHash, job.dedupFingerprint, part.sha256, uri, commitTime,
                        ))
                        jobs.update(verifying.copy(
                            status = JobStatus.COMPLETED, bytesTransferred = aligned(part.length),
                            pendingUri = null, publishedUri = uri, updatedAt = commitTime,
                        ))
                    }
                }
            }
            report(camera, stage, DiagnosticKind.SUCCEEDED, started = started)
        } catch (_: JobStopped) {
            // A command already sent to the camera may finish. Keep only the durable checkpoint.
        } catch (failure: ProtocolFailure) {
            if (failure.breaksSession && (camera.broken.isCompleted || coordinator.active.value !== camera)) throw failure
            report(camera, stage, DiagnosticKind.FAILED, failure, started)
            mutate(job.jobId, IN_FLIGHT) {
                it.withFailure(failure, failureStatus(failure))
                    .copy(bytesTransferred = minOf(it.bytesTransferred, aligned(file.length())))
            }
        } finally {
            withContext(NonCancellable) {
                val terminal = mutations.withLock {
                    activeJobId = null
                    jobs.find(job.jobId)?.takeIf { it.status in TERMINAL }
                }
                terminal?.let { purge(it) }
            }
        }
    }

    private suspend fun report(
        camera: ReadyCamera,
        stage: DiagnosticStage,
        kind: DiagnosticKind,
        failure: ProtocolFailure? = null,
        started: TimeMark? = null,
    ) {
        try {
            diagnostics?.record(
                camera.state.sessionId, stage, kind, failure,
                durationMs = started?.elapsedNow()?.inWholeMicroseconds?.div(1_000.0),
            )
        } catch (_: android.database.SQLException) {
            // A diagnostic write must not turn a usable checkpoint into a failed transfer.
        }
    }

    private suspend fun fail(job: TransferJob, failure: ProtocolFailure) {
        mutate(job.jobId, IN_FLIGHT) { it.withFailure(failure, failureStatus(failure)) }
    }

    private fun failureStatus(failure: ProtocolFailure): JobStatus =
        if (failure.reason == FailureReason.STORAGE_LOW) JobStatus.PAUSED else JobStatus.FAILED

    private fun TransferJob.withFailure(failure: ProtocolFailure, next: JobStatus): TransferJob = copy(
        status = next, errorLayer = failure.layer, errorCode = failure.reason,
        errorDetail = listOfNotNull(
            failure.ptpCode?.let { "ptp=0x${it.toString(16)}" },
            failure.gattStatus?.let { "gatt=$it" },
            failure.gattOperation?.let { "gatt_operation=$it" },
            failure.wifiFailureStatus?.let { "wifi=$it" },
            failure.requiredBytes?.let { "required_bytes=$it" },
            failure.availableBytes?.let { "available_bytes=$it" },
        ).joinToString(" ").ifEmpty { null },
    )

    private suspend fun mutate(id: String, from: Set<JobStatus>, change: (TransferJob) -> TransferJob): TransferJob? =
        mutations.withLock {
            jobs.find(id)?.takeIf { it.status in from }?.let { job ->
                change(job).copy(updatedAt = now()).also { jobs.update(it) }
            }
        }

    private suspend fun reconcile(file: File, checkpoint: Long) = withContext(Dispatchers.IO) {
        if (!partDirectory.isDirectory && !partDirectory.mkdirs()) throw ProtocolFailure(FailureReason.STORAGE_IO)
        if (file.exists()) {
            try {
                RandomAccessFile(file, "rw").use { open ->
                    val retained = minOf(aligned(open.length()), aligned(checkpoint))
                    if (retained != open.length()) {
                        open.channel.truncate(retained)
                        open.fd.sync()
                    }
                }
            } catch (_: IOException) {
                throw ProtocolFailure(FailureReason.STORAGE_IO)
            }
        }
    }

    private suspend fun purge(job: TransferJob) = withContext(Dispatchers.IO) {
        partFile(job.jobId).delete()
        job.pendingUri?.let { publisher.discardPending(it) }
    }

    private fun partFile(id: String): File = File(partDirectory, "${UUID.fromString(id)}.part")
    private fun aligned(bytes: Long): Long = bytes / PartFileTransfer.BLOCK_ALIGNMENT * PartFileTransfer.BLOCK_ALIGNMENT
    private fun now(): Long = System.currentTimeMillis()

    private class JobStopped : RuntimeException()
    private data class PreparedBatch(
        val camera: ReadyCamera,
        val revision: Int,
        val batchId: String,
        val objects: Map<String, PtpObjectInfo>,
    )

    companion object {
        private val QUEUED = setOf(JobStatus.QUEUED)
        private val DOWNLOADING = setOf(JobStatus.DOWNLOADING)
        private val VERIFYING = setOf(JobStatus.VERIFYING)
        private val CHECKPOINTABLE = setOf(JobStatus.DOWNLOADING, JobStatus.PAUSED)
        private val IN_FLIGHT = setOf(JobStatus.PREPARING, JobStatus.DOWNLOADING, JobStatus.VERIFYING)
        private val PAUSABLE = setOf(JobStatus.QUEUED, JobStatus.PREPARING, JobStatus.DOWNLOADING)
        private val RETRYABLE = setOf(JobStatus.PAUSED, JobStatus.FAILED)
        private val CANCELLABLE = PAUSABLE + RETRYABLE
        private val TERMINAL = setOf(JobStatus.COMPLETED, JobStatus.CANCELLED)
    }
}
