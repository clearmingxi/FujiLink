package com.fujilink.feature.gallery

import android.database.SQLException
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.data.CameraMedia
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.CatalogRequestExpired
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.feature.ui.UiError
import com.fujilink.feature.ui.UiErrorMapper
import com.fujilink.feature.viewer.ViewerRequest
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryViewModel(private val media: CameraMedia) : ViewModel() {
    constructor(data: FujiLinkData) : this(data.cameraMedia)

    private val connection = media.connection
    private val queue = media.queue
    private val catalog = MutableStateFlow(Catalog())
    private val viewport = MutableStateFlow(Viewport())
    private val controls = MutableStateFlow(Controls())
    private val thumbnails = MutableStateFlow<Map<UInt, Bitmap>>(emptyMap())
    val images = thumbnails.asStateFlow()
    val transferState = queue.state

    private val importHistory = connection.state.map { (it as? ConnectionState.Ready)?.cameraKey }
        .distinctUntilChanged().flatMapLatest { key ->
            if (key == null) flowOf(emptyList()) else queue.observeImportedMedia(key)
        }.map(::ImportHistoryIndex)

    val state = combine(catalog, importHistory, queue.progress, controls, connection.state) { catalog, imports, jobs, controls, link ->
        val session = catalog.session
        val days = if (session == null) emptyList() else {
            val active = jobs.filter { it.cameraKey == session.cameraKey && it.transportMode == session.mode && it.status in pendingJobs }
                .groupBy { it.storageId to it.fileName }
            galleryDays(catalog.handles, catalog.described, catalog.failed, session, catalog.filter, imports) { info ->
                active[info.storageId.toLong() to info.filename].orEmpty().any { job ->
                    job.captureTime == info.captureDate && (session.mode == TransportMode.WIFI || info.size == job.expectedSize)
                }
            }
        }
        GalleryUiState(
            session, catalog.filter, days, catalog.selected,
            knownSelectedBytes = if (session?.mode == TransportMode.USB) {
                catalog.selected.sumOf { catalog.described[it]?.size?.coerceAtLeast(0) ?: 0L }
            } else 0L,
            hasUnknownSelectedSize = catalog.selected.isNotEmpty() && session?.mode == TransportMode.WIFI,
            refreshing = controls.refreshing,
            submitting = controls.submitting,
            message = controls.message,
            error = controls.error ?: (link as? ConnectionState.Error)?.failure?.let(UiErrorMapper::map),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, GalleryUiState())

    private var savedScrollSessionId: UUID? = null
    private var savedScrollIndex = 0
    private var savedScrollOffset = 0

    init {
        viewModelScope.launch {
            combine(connection.state, connection.handles) { link, handles -> (link as? ConnectionState.Ready) to handles }
                .collect { (session, handles) ->
                    if (catalog.value.session?.sessionId != session?.sessionId) {
                        thumbnails.value = emptyMap()
                        savedScrollSessionId = session?.sessionId
                        savedScrollIndex = 0
                        savedScrollOffset = 0
                    }
                    catalog.update { previous ->
                        when {
                            session == null -> Catalog()
                            session.sessionId != previous.session?.sessionId -> Catalog(session, handles)
                            previous.handles == handles -> previous
                            else -> {
                                val remaining = handles.toHashSet()
                                previous.copy(
                                    handles = handles,
                                    described = previous.described.filterKeys { it in remaining },
                                    failed = previous.failed.intersect(remaining),
                                    selected = previous.selected.filter { it in remaining },
                                )
                            }
                        }
                    }
                }
        }
        viewModelScope.launch { loadViewport() }
    }

    /** Visible handles are supplied by the grid, including both members of an on-screen pair. */
    fun updateViewport(sessionId: UUID, visibleHandles: List<UInt>, scrolling: Boolean) {
        viewport.value = Viewport(sessionId, visibleHandles.distinct(), scrolling)
    }

    fun clearViewport(sessionId: UUID) {
        viewport.update { current -> if (current.sessionId == sessionId) Viewport() else current }
    }

    fun saveScrollPosition(sessionId: UUID, index: Int, offset: Int) {
        if (catalog.value.session?.sessionId == sessionId) {
            savedScrollSessionId = sessionId
            savedScrollIndex = index.coerceAtLeast(0)
            savedScrollOffset = offset.coerceAtLeast(0)
        }
    }

    fun scrollPosition(sessionId: UUID?): Pair<Int, Int> =
        if (sessionId != null && sessionId == savedScrollSessionId) savedScrollIndex to savedScrollOffset else 0 to 0

    private suspend fun loadViewport() {
        val pending = mutableMapOf<UInt, Job>()
        var lastSession: UUID? = null
        var dispatch: Job? = null
        val liveCatalog = catalog.map { Demand(it.session, it.handles, it.reload) }.distinctUntilChanged()
        combine(liveCatalog, viewport, ::Pair).collect { (demand, view) ->
            dispatch?.cancel()
            val session = demand.session
            if (lastSession != session?.sessionId) {
                pending.values.toList().forEach(Job::cancel)
                pending.clear()
                thumbnails.value = emptyMap()
                lastSession = session?.sessionId
            }
            if (session == null) return@collect

            val window = if (view.sessionId == session.sessionId) {
                visibleWindow(demand.handles, view.handles)
            } else emptySet()
            val wanted = if (view.scrolling) emptySet() else window
            try {
                // Keep only the current window. During a gesture, drain only a command already on the wire.
                connection.retainCatalogRequests(session, wanted)
            } catch (_: ProtocolFailure) {
                pending.values.toList().forEach(Job::cancel)
                return@collect
            }
            pending.filterKeys { it !in wanted }.values.forEach(Job::cancel)
            // Keep loaded bitmaps across tab/viewer transitions; only trim off-screen tiles within an active viewport.
            if (!view.scrolling && view.sessionId == session.sessionId && window.isNotEmpty()) {
                thumbnails.update { images -> images.filterKeys { it in window } }
            }
            if (wanted.isEmpty()) return@collect

            dispatch = viewModelScope.launch {
                delay(SCROLL_SETTLE_MS)
                for (handle in wanted) {
                    val current = catalog.value
                    if (handle in pending || handle in current.failed || handle in current.noThumbnail || handle in thumbnails.value) continue
                    val job = viewModelScope.launch(start = CoroutineStart.LAZY) { load(session, handle) }
                    pending[handle] = job
                    job.invokeOnCompletion { if (pending[handle] === job) pending.remove(handle) }
                    job.start()
                }
            }
        }
    }

    private suspend fun load(session: ConnectionState.Ready, handle: UInt) {
        if (viewport.value.scrolling || viewport.value.sessionId != session.sessionId) return
        var info: PtpObjectInfo? = null
        try {
            info = catalog.value.described[handle] ?: connection.describe(session, handle).also { fetched ->
                catalog.update { current ->
                    if (current.session?.sessionId == session.sessionId && handle in current.handles) {
                        current.copy(described = current.described + (handle to fetched))
                    } else current
                }
            }
            if (!info.isGalleryMedia(session.mode) || viewport.value.scrolling || viewport.value.sessionId != session.sessionId) return
            val image = media.thumbnail(session, handle)
            if (catalog.value.session == session && viewport.value.sessionId == session.sessionId && !viewport.value.scrolling) {
                thumbnails.update { it + (handle to image) }
            }
        } catch (_: CatalogRequestExpired) {
            // A queued request left the current window.
        } catch (failure: ProtocolFailure) {
            if (failure.reason != FailureReason.SESSION_LOST) {
                catalog.update { current ->
                    if (current.session?.sessionId != session.sessionId) current
                    else if (failure.reason.isMissingVideoThumbnail(info?.kind)) {
                        current.copy(noThumbnail = current.noThumbnail + handle)
                    } else {
                        current.copy(failed = current.failed + handle)
                    }
                }
            }
        }
    }

    fun selectFilter(filter: GalleryFilter) {
        catalog.update { current ->
            if (current.session?.mode?.let(filter::availableIn) == true) current.copy(filter = filter) else current
        }
    }

    fun toggleSelection(cell: GalleryCell) = updateSelection(cell.media.map { it.info.handle }, toggle = true)

    fun selectDay(day: LocalDate) {
        val handles = state.value.days.firstOrNull { it.date == day }?.cells.orEmpty().flatMap(GalleryCell::handles)
        updateSelection(handles, toggle = false)
    }

    private fun updateSelection(handles: List<UInt>, toggle: Boolean) {
        catalog.update { current ->
            val valid = handles.filter { handle -> current.session?.let { current.described[handle]?.isGalleryMedia(it.mode) } == true }
            val selected = if (toggle && current.selected.containsAll(valid)) current.selected - valid.toSet()
            else (current.selected + valid).distinct()
            current.copy(selected = selected)
        }
    }

    fun clearSelection() = catalog.update { it.copy(selected = emptyList()) }

    fun refresh() {
        val session = catalog.value.session?.takeIf { it.mode == TransportMode.WIFI } ?: return
        if (controls.value.refreshing) return
        controls.update { it.copy(refreshing = true, error = null) }
        viewModelScope.launch {
            try {
                connection.refreshCatalog(session)
                catalog.update {
                    if (it.session == session) it.copy(failed = emptySet(), noThumbnail = emptySet(), reload = it.reload + 1) else it
                }
            } catch (failure: ProtocolFailure) {
                controls.update { it.copy(error = UiErrorMapper.map(failure)) }
            } finally {
                controls.update { it.copy(refreshing = false) }
            }
        }
    }

    fun enqueueSelection() {
        val current = catalog.value
        val session = current.session ?: return
        if (current.selected.isEmpty() || controls.value.submitting) return
        controls.update { it.copy(submitting = true, message = null, error = null) }
        viewModelScope.launch {
            try {
                val result = queue.enqueue(session, current.selected)
                catalog.update { if (it.session == session) it.copy(selected = it.selected - current.selected.toSet()) else it }
                val message = if (result.duplicates == 0) "已将 ${result.jobIds.size} 项加入传输队列"
                else "已加入 ${result.jobIds.size} 项，${result.duplicates} 项已导入或正在排队"
                controls.update { it.copy(message = message) }
            } catch (failure: ProtocolFailure) {
                controls.update { it.copy(error = UiErrorMapper.map(failure)) }
            } catch (_: SQLException) {
                controls.update { it.copy(error = UiErrorMapper.map(ProtocolFailure(FailureReason.STORAGE_IO))) }
            } finally {
                controls.update { it.copy(submitting = false) }
            }
        }
    }

    suspend fun disconnect() = connection.disconnect()

    fun dismissMessage(message: String) = controls.update { if (it.message == message) it.copy(message = null) else it }

    fun openViewer(cell: GalleryCell): ViewerRequest? {
        val ui = state.value
        val current = catalog.value
        val session = ui.session?.takeIf { it == current.session } ?: return null
        if (cell.media.isEmpty() || current.described[cell.handle] == null) return null
        val order = ui.days.asSequence().flatMap { it.cells.asSequence() }
            .filter { it.media.isNotEmpty() || ui.filter == GalleryFilter.ALL }
            .flatMap { it.handles.asSequence() }.distinct().toList()
        if (cell.handle !in order) return null
        val pairs = buildMap {
            for (day in ui.days) {
                for (item in day.cells) {
                    if (item.media.size > 1) {
                        val handles = item.handles
                        for (handle in handles) put(handle, handles)
                    }
                }
            }
        }
        return ViewerRequest(session, order, cell.handle, current.described, pairs)
    }

    private data class Catalog(
        val session: ConnectionState.Ready? = null,
        val handles: List<UInt> = emptyList(),
        val described: Map<UInt, PtpObjectInfo> = emptyMap(),
        val failed: Set<UInt> = emptySet(),
        val noThumbnail: Set<UInt> = emptySet(),
        val selected: List<UInt> = emptyList(),
        val filter: GalleryFilter = GalleryFilter.ALL,
        val reload: Long = 0,
    )

    private data class Demand(val session: ConnectionState.Ready?, val handles: List<UInt>, val reload: Long)
    private data class Viewport(val sessionId: UUID? = null, val handles: List<UInt> = emptyList(), val scrolling: Boolean = false)
    private data class Controls(
        val refreshing: Boolean = false, val submitting: Boolean = false, val message: String? = null, val error: UiError? = null,
    )

    companion object {
        internal const val SCROLL_SETTLE_MS = 80L
        private const val OVERSCAN = 10
        private val pendingJobs = setOf(JobStatus.QUEUED, JobStatus.PREPARING, JobStatus.DOWNLOADING, JobStatus.VERIFYING)

        private fun visibleWindow(handles: List<UInt>, visible: List<UInt>): Set<UInt> {
            val positions = visible.map(handles::indexOf).filter { it >= 0 }
            if (positions.isEmpty()) return emptySet()
            val start = positions.min()
            val end = positions.max()
            return buildSet {
                for (position in positions) add(handles[position])
                for (distance in 1..OVERSCAN) {
                    handles.getOrNull(end + distance)?.let(::add)
                    handles.getOrNull(start - distance)?.let(::add)
                }
            }
        }
    }
}
