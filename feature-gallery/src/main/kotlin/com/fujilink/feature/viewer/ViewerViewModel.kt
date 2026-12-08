package com.fujilink.feature.viewer

import android.database.SQLException
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.data.CameraMedia
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.feature.gallery.ImportHistoryIndex
import com.fujilink.feature.gallery.isGalleryMedia
import com.fujilink.feature.ui.UiError
import com.fujilink.feature.ui.UiErrorMapper
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ViewerRequest(
    val session: ConnectionState.Ready,
    val handles: List<UInt>,
    val startHandle: UInt,
    val described: Map<UInt, PtpObjectInfo> = emptyMap(),
) {
    init {
        require(startHandle in handles)
    }
}

enum class PreviewLevel { L1, L2, L3 }
data class ViewerImage(val bitmap: Bitmap, val level: PreviewLevel)

data class ViewerUiState(
    val page: Int,
    val info: PtpObjectInfo? = null,
    val image: ViewerImage? = null,
    val loading: Boolean = true,
    val imported: Boolean = false,
    val publishedUri: String? = null,
    val knownFileSize: Long? = null,
    val connected: Boolean = false,
    val canDownload: Boolean = false,
    val submitting: Boolean = false,
    val message: String? = null,
    val error: UiError? = null,
)

class ViewerViewModel(private val media: CameraMedia, private val request: ViewerRequest) : ViewModel() {
    constructor(data: FujiLinkData, request: ViewerRequest) : this(data.cameraMedia, request)

    val pageCount = request.handles.size
    val initialPage = request.handles.indexOf(request.startHandle)
    private val selection = MutableStateFlow(Page(initialPage))
    private val frame = MutableStateFlow(Frame(initialPage, request.described[request.startHandle]))
    private val controls = MutableStateFlow(Controls())
    private val session = request.session
    private val history = media.queue.observeImportedMedia(session.cameraKey).map(::ImportHistoryIndex)
    private val described = request.described.toMutableMap()

    val state = combine(frame, controls, history, media.queue.progress, media.connection.state) { frame, controls, history, jobs, link ->
        val info = frame.info
        val imported = info?.let { history.matches(session, it) }.orEmpty()
        val verifiedJob = jobs.firstOrNull { it.jobId == controls.submitted[info?.handle] && it.status == JobStatus.COMPLETED }
        // Wi-Fi catalog matches can be ambiguous. Share a confirmed publication, or an exact USB match with a timestamp.
        val publishedUri = verifiedJob?.publishedUri ?: if (session.mode == TransportMode.USB && !info?.captureDate.isNullOrEmpty()) {
            imported.singleOrNull()?.publishedUri
        } else null
        val connected = (link as? ConnectionState.Ready)?.sessionId == session.sessionId
        ViewerUiState(
            page = frame.page, info = info, image = frame.image, loading = frame.loading,
            imported = imported.isNotEmpty() || verifiedJob != null,
            publishedUri = publishedUri,
            knownFileSize = verifiedJob?.expectedSize ?: info?.size?.takeIf { session.mode == TransportMode.USB },
            connected = connected,
            canDownload = connected && info?.isGalleryMedia(session.mode) == true,
            submitting = controls.submitting,
            message = controls.message.takeIf { controls.feedbackPage == frame.page },
            error = controls.error.takeIf { controls.feedbackPage == frame.page } ?: frame.error
                ?: (link as? ConnectionState.Error)?.failure?.let(UiErrorMapper::map),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ViewerUiState(initialPage, frame.value.info))

    init {
        viewModelScope.launch {
            selection.collectLatest { selection -> load(selection.index) }
        }
    }

    fun showPage(index: Int) {
        if (index in request.handles.indices && index != selection.value.index) selection.value = Page(index)
    }

    fun retryPreview() = selection.update { it.copy(retry = it.retry + 1) }

    private suspend fun load(index: Int) {
        val handle = request.handles[index]
        val existing = frame.value.takeIf { it.page == index }
        frame.value = Frame(index, described[handle], existing?.image)
        try {
            val info = described[handle] ?: media.connection.previewInfo(session, handle).also { described[handle] = it }
            frame.update { it.copy(info = info) }
            if (!info.isGalleryMedia(session.mode)) throw ProtocolFailure(FailureReason.UNSUPPORTED_MEDIA)

            coroutineScope {
                var thumbnailFailure: ProtocolFailure? = null
                val thumbnail = launch {
                    try {
                        val bitmap = media.thumbnail(session, handle, fromViewer = true)
                        frame.update { if (it.image == null) it.copy(image = ViewerImage(bitmap, PreviewLevel.L1)) else it }
                    } catch (failure: ProtocolFailure) {
                        thumbnailFailure = failure
                    }
                }
                if (info.kind != MediaKind.MOV) {
                    delay(HIGH_RES_DELAY_MS)
                    val bitmap = media.preview(session, handle)
                    val level = if (session.mode == TransportMode.WIFI) PreviewLevel.L2 else PreviewLevel.L3
                    frame.update { it.copy(image = ViewerImage(bitmap, level)) }
                    thumbnail.cancel()
                } else {
                    thumbnail.join()
                    thumbnailFailure?.let { throw it }
                }
            }
        } catch (failure: ProtocolFailure) {
            frame.update { it.copy(error = UiErrorMapper.map(failure)) }
        } finally {
            frame.update { it.copy(loading = false) }
        }
    }

    fun enqueueCurrent() {
        val current = frame.value
        val info = current.info?.takeIf { it.isGalleryMedia(session.mode) } ?: return
        if (controls.value.submitting || !state.value.connected) return
        controls.update { it.copy(submitting = true, feedbackPage = current.page, message = null, error = null) }
        viewModelScope.launch {
            try {
                val result = media.queue.enqueue(session, listOf(info.handle))
                val job = result.jobIds.singleOrNull()
                controls.update {
                    it.copy(
                        submitted = if (job == null) it.submitted else it.submitted + (info.handle to job),
                        message = if (job == null) "这项已导入或正在排队" else "已加入传输队列",
                    )
                }
            } catch (failure: ProtocolFailure) {
                controls.update { it.copy(error = UiErrorMapper.map(failure)) }
            } catch (_: SQLException) {
                controls.update { it.copy(error = UiErrorMapper.map(ProtocolFailure(FailureReason.STORAGE_IO))) }
            } finally {
                controls.update { it.copy(submitting = false) }
            }
        }
    }

    private data class Page(val index: Int, val retry: Long = 0)
    private data class Frame(
        val page: Int, val info: PtpObjectInfo? = null, val image: ViewerImage? = null,
        val loading: Boolean = true, val error: UiError? = null,
    )
    private data class Controls(
        val submitting: Boolean = false, val submitted: Map<UInt, String> = emptyMap(),
        val feedbackPage: Int? = null, val message: String? = null, val error: UiError? = null,
    )

    companion object {
        internal const val HIGH_RES_DELAY_MS = 150L
    }
}
