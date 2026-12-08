package com.fujilink.feature.home

import android.database.SQLException
import android.hardware.usb.UsbDevice
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.FujiLinkData
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.JobStatus
import com.fujilink.data.diag.RedactionGuard
import com.fujilink.feature.ui.UiError
import com.fujilink.feature.ui.UiErrorMapper
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SavedCamera(val cameraKey: String, val name: String, val lastConnectedAt: Long)

sealed interface WirelessAction {
    data object Add : WirelessAction
    data class Connect(val cameraKey: String, val pair: Boolean = false) : WirelessAction
    data class Retry(val pair: Boolean = false) : WirelessAction
    data class Resume(val cameraKey: String) : WirelessAction
}

enum class ConnectionStep(val title: String) {
    BLUETOOTH("蓝牙连接"), HOTSPOT("唤醒相机热点"), JOIN("加入热点 · 保持 5G"), CATALOG("加载相册");
}

data class HomeProgress(val step: ConnectionStep, val elapsedMs: Long)

data class HomeUiState(
    val savedCameras: List<SavedCamera> = emptyList(),
    val usbAttached: Boolean = false,
    val connection: ConnectionState = ConnectionState.Disconnected,
    val progress: HomeProgress? = null,
    val connecting: Boolean = false,
    val cancelling: Boolean = false,
    val pendingCount: Int = 0,
    val checkpointBytes: Long = 0,
    val error: UiError? = null,
)

class HomeViewModel(private val data: FujiLinkData) : ViewModel() {
    private val connection = data.connection
    private val queue = data.queue
    private val work = MutableStateFlow(Work())
    private val pending = queue.progress.map { jobs -> jobs.filter { it.status in resumable } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    private var connectJob: Job? = null
    private var lastWifiKey: String? = null
    private var resumeCameraKey: String? = null
    private val gallery = Channel<ConnectionState.Ready>(Channel.CONFLATED)
    val openGallery = gallery.receiveAsFlow()

    val state = combine(connection.state, connection.usbAttached, data.profiles.observe(), pending, work) { link, usb, profiles, pending, work ->
        val failure = when (link) {
            is ConnectionState.Error -> link.failure
            is ConnectionState.Recovering -> link.cause
            else -> null
        }
        HomeUiState(
            savedCameras = profiles.filter { it.bleAddress != null }.map { profile ->
                SavedCamera(profile.cameraKey, RedactionGuard.redact(profile.modelName ?: profile.displayName), profile.lastConnectedAt)
            },
            usbAttached = usb,
            connection = link,
            progress = work.progress?.takeIf { link.step() == it.step },
            connecting = work.connecting || link.step() != null || link is ConnectionState.Recovering,
            cancelling = work.cancelling,
            pendingCount = pending.size,
            checkpointBytes = pending.sumOf { it.bytesTransferred },
            error = work.error ?: failure?.let(UiErrorMapper::map),
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    init {
        viewModelScope.launch {
            connection.state.map { it.step() }.distinctUntilChanged().collectLatest { step ->
                if (step == null) {
                    work.update { it.copy(progress = null) }
                } else {
                    val started = TimeSource.Monotonic.markNow()
                    while (true) {
                        work.update { it.copy(progress = HomeProgress(step, started.elapsedNow().inWholeMilliseconds)) }
                        delay(100)
                    }
                }
            }
        }
    }

    fun addCamera() = connectWireless(UUID.randomUUID().toString(), pair = true)

    fun runWirelessAction(action: WirelessAction) {
        when (action) {
            WirelessAction.Add -> addCamera()
            is WirelessAction.Connect -> connectWireless(action.cameraKey, action.pair)
            is WirelessAction.Retry -> retryWifi(action.pair)
            is WirelessAction.Resume -> {
                resumeCameraKey = action.cameraKey
                connectWireless(action.cameraKey)
            }
        }
    }

    fun connectWireless(cameraKey: String, pair: Boolean = false) {
        startConnection(cameraKey, TransportMode.WIFI) {
            lastWifiKey = cameraKey
            if (pair) data.pairWifi(cameraKey) else data.connectWifi(cameraKey)
        }
    }

    fun retryWifi(pair: Boolean = false) {
        val key = lastWifiKey ?: state.value.savedCameras.firstOrNull()?.cameraKey
        if (key == null) addCamera() else connectWireless(key, pair)
    }

    /** Called after USB permission with the profile key selected for this device. */
    fun connectUsb(cameraKey: String, device: UsbDevice) =
        startConnection(cameraKey, TransportMode.USB) { data.connectUsb(cameraKey, device) }

    fun showUsbError(reason: FailureReason) {
        resumeCameraKey = null
        setError(ProtocolFailure(reason))
    }

    fun cancelConnection() = disconnect()

    fun disconnect() {
        if (work.value.cancelling) return
        work.update { it.copy(cancelling = true) }
        viewModelScope.launch {
            try {
                connectJob?.cancelAndJoin()
                resumeCameraKey = null
                connection.disconnect()
            } finally {
                work.update { it.copy(cancelling = false, error = null) }
            }
        }
    }

    fun deleteProfile(cameraKey: String) {
        viewModelScope.launch {
            try {
                if ((connection.state.value as? ConnectionState.Ready)?.cameraKey == cameraKey) connection.disconnect()
                data.profiles.delete(cameraKey)
                if (lastWifiKey == cameraKey) lastWifiKey = null
            } catch (_: SQLException) {
                setError(ProtocolFailure(FailureReason.STORAGE_IO))
            }
        }
    }

    fun resumePending(
        onUsbPermission: (cameraKey: String) -> Unit,
        onWirelessAction: (WirelessAction) -> Unit = ::runWirelessAction,
    ) {
        val current = connection.state.value as? ConnectionState.Ready
        val target = current?.let { ready -> pending.value.firstOrNull { it.cameraKey == ready.cameraKey && it.transportMode == ready.mode } }
            ?: pending.value.firstOrNull() ?: return
        if (current?.cameraKey == target.cameraKey && current.mode == target.transportMode) {
            viewModelScope.launch { resume(current) }
        } else if (target.transportMode == TransportMode.USB) {
            resumeCameraKey = target.cameraKey
            onUsbPermission(target.cameraKey)
        } else {
            onWirelessAction(WirelessAction.Resume(target.cameraKey))
        }
    }

    private fun startConnection(cameraKey: String, mode: TransportMode, start: suspend () -> Unit) {
        if (connectJob?.isActive == true || work.value.cancelling) return
        work.update { it.copy(connecting = true, error = null) }
        val previous = (connection.state.value as? ConnectionState.Ready)?.sessionId
        connectJob = viewModelScope.launch {
            try {
                start()
                val result = connection.state.first { state ->
                    state is ConnectionState.Error || state is ConnectionState.Ready && state.sessionId != previous &&
                        state.cameraKey == cameraKey && state.mode == mode
                }
                if (result is ConnectionState.Ready) {
                    if (resumeCameraKey == cameraKey) {
                        resumeCameraKey = null
                        resume(result)
                    }
                    gallery.trySend(result)
                }
            } catch (failure: ProtocolFailure) {
                setError(failure)
            } catch (_: SQLException) {
                setError(ProtocolFailure(FailureReason.STORAGE_IO))
            } finally {
                work.update { it.copy(connecting = false) }
            }
        }
    }

    private suspend fun resume(ready: ConnectionState.Ready) {
        try {
            pending.value.filter {
                it.cameraKey == ready.cameraKey && it.transportMode == ready.mode && it.status != JobStatus.QUEUED
            }.forEach { queue.retry(it.jobId) }
        } catch (failure: ProtocolFailure) {
            setError(failure)
        } catch (_: SQLException) {
            setError(ProtocolFailure(FailureReason.STORAGE_IO))
        }
    }

    private fun setError(failure: ProtocolFailure) = work.update { it.copy(error = UiErrorMapper.map(failure)) }

    private data class Work(
        val progress: HomeProgress? = null, val connecting: Boolean = false, val cancelling: Boolean = false, val error: UiError? = null,
    )

    companion object {
        private val resumable = setOf(JobStatus.QUEUED, JobStatus.PAUSED, JobStatus.FAILED)

        private fun ConnectionState.step(): ConnectionStep? = when (this) {
            ConnectionState.BleScanning, ConnectionState.BleConnecting, ConnectionState.BlePairing -> ConnectionStep.BLUETOOTH
            ConnectionState.WifiWaking -> ConnectionStep.HOTSPOT
            ConnectionState.WifiJoining -> ConnectionStep.JOIN
            is ConnectionState.SessionOpening -> ConnectionStep.CATALOG
            else -> null
        }
    }
}
