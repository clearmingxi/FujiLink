package com.fujilink.data.coordinator

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.ptp.FujiCardSession
import com.fujilink.core.protocol.ptp.FujiUsbSession
import com.fujilink.core.protocol.ptp.FujiWifiLink
import com.fujilink.core.protocol.ptp.FujiWifiSession
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.PtpDeviceInfo
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.core.protocol.ptp.useSession
import com.fujilink.data.diag.DiagnosticDevice
import com.fujilink.data.diag.DiagnosticKind
import com.fujilink.data.diag.DiagnosticStage
import com.fujilink.data.diag.RedactedDiagnosticLogger
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class TransportMode { WIFI, USB }

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object UsbAttached : ConnectionState
    data object BleScanning : ConnectionState
    data object BleConnecting : ConnectionState
    data object BlePairing : ConnectionState
    data object WifiWaking : ConnectionState
    data object WifiJoining : ConnectionState
    data class SessionOpening(val mode: TransportMode) : ConnectionState
    data class Ready(
        val sessionId: UUID,
        val cameraKey: String,
        val mode: TransportMode,
        val profile: CameraCapabilityProfile,
        val deviceInfo: PtpDeviceInfo?,
    ) : ConnectionState
    data class Recovering(val attempt: Int, val cause: ProtocolFailure) : ConnectionState
    data class Error(val failure: ProtocolFailure) : ConnectionState
}

class ConnectionCoordinator(
    private val scope: CoroutineScope,
    private val diagnostics: RedactedDiagnosticLogger? = null,
    private val clock: TimeSource = TimeSource.Monotonic,
    private val romLabel: String? = null,
    private val ioContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val lifecycle = Mutex()
    private val mutableState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    private val mutableHandles = MutableStateFlow<List<UInt>>(emptyList())
    private val mutableActive = MutableStateFlow<ReadyCamera?>(null)
    private var connection: Job? = null
    private var lastWifiRelease: TimeMark? = null
    private val mutableUsbAttached = MutableStateFlow(false)

    val state = mutableState.asStateFlow()
    val handles = mutableHandles.asStateFlow()
    val usbAttached = mutableUsbAttached.asStateFlow()
    internal val active = mutableActive.asStateFlow()

    /** Platform and test transports supply the same BLE and network session factory. */
    suspend fun connectWifi(
        cameraKey: String,
        buildLink: ((ConnectionState) -> Unit) -> FujiWifiLink,
    ) = replaceConnection {
        var attempt = Attempt()
        val link = buildLink { attempt.move(it) }
        var recoveries = 0
        while (true) {
            lastWifiRelease?.let { delay(5_000L - it.elapsedNow().inWholeMilliseconds) }
            val failure = try {
                coroutineScope {
                    val arbiter = SessionCommandArbiter(this, ioContext)
                    try {
                        link.useSession(
                            onWifiWaking = { attempt.move(ConnectionState.WifiWaking) },
                            runHeartbeat = { heartbeat -> arbiter.submit(SessionPriority.CONTROL, command = heartbeat) },
                        ) { handles ->
                            holdReady(attempt, cameraKey, TransportMode.WIFI, this, handles, arbiter)
                        }
                    } finally {
                        arbiter.shutdown()
                    }
                }
            } catch (failure: ProtocolFailure) {
                failure
            } finally {
                lastWifiRelease = clock.markNow()
            }

            if (recoveries == MAX_WIFI_RECOVERIES || !failure.recoverableWifi(attempt.wasReady || recoveries > 0)) {
                attempt.move(ConnectionState.Error(failure), failure)
                break
            }
            attempt.move(ConnectionState.Recovering(++recoveries, failure), failure)
            attempt = Attempt()
        }
    }

    /** The caller opens a read-only PTP transport after obtaining device permission. */
    suspend fun connectUsb(
        cameraKey: String,
        openTransport: suspend () -> PtpByteTransport,
        remember: suspend (PtpDeviceInfo?) -> Unit = {},
    ) = replaceConnection {
        val attempt = Attempt()
        attempt.move(ConnectionState.SessionOpening(TransportMode.USB))
        try {
            withContext(ioContext) {
                FujiUsbSession(openTransport()).useSession { handles ->
                    val deviceInfo = try {
                        getDeviceInfo()
                    } catch (failure: ProtocolFailure) {
                        if (failure.reason != FailureReason.PTP_REFUSED) throw failure
                        null
                    }
                    remember(deviceInfo)
                    coroutineScope {
                        val arbiter = SessionCommandArbiter(this, ioContext)
                        holdReady(attempt, cameraKey, TransportMode.USB, this@useSession, handles, arbiter, deviceInfo)
                    }
                }
            }
        } catch (failure: ProtocolFailure) {
            attempt.move(ConnectionState.Error(failure), failure)
        }
    }

    suspend fun setUsbAttached(attached: Boolean) = lifecycle.withLock {
        mutableUsbAttached.value = attached
        if (connection?.isActive != true && mutableState.value !is ConnectionState.Error) {
            mutableState.value = restingState()
        }
    }

    suspend fun disconnect() = lifecycle.withLock {
        connection?.cancelAndJoin()
        connection = null
        mutableState.value = restingState()
    }

    /** The platform has removed the device backing the current USB session. */
    suspend fun onUsbDetached() = lifecycle.withLock {
        val link = mutableState.value
        if (link is ConnectionState.Ready && link.mode == TransportMode.USB ||
            link is ConnectionState.SessionOpening && link.mode == TransportMode.USB
        ) {
            connection?.cancelAndJoin()
            connection = null
            mutableState.value = ConnectionState.Error(ProtocolFailure(FailureReason.USB_DISCONNECTED))
        }
    }

    private fun restingState(): ConnectionState =
        if (usbAttached.value) ConnectionState.UsbAttached else ConnectionState.Disconnected

    suspend fun describe(session: ConnectionState.Ready, handle: UInt): PtpObjectInfo =
        requireCamera(session).run(SessionPriority.CATALOG_LAZY, handle) { describe(handle) }

    suspend fun thumbnail(session: ConnectionState.Ready, handle: UInt): ByteArray =
        requireCamera(session).run(SessionPriority.CATALOG_LAZY, handle) { thumbnail(handle) }

    suspend fun previewInfo(session: ConnectionState.Ready, handle: UInt): PtpObjectInfo =
        requireCamera(session).run(SessionPriority.USER_PREVIEW) { describe(handle) }

    suspend fun previewThumbnail(session: ConnectionState.Ready, handle: UInt): ByteArray =
        requireCamera(session).run(SessionPriority.USER_PREVIEW) { thumbnail(handle) }

    suspend fun preview(session: ConnectionState.Ready, handle: UInt): ByteArray =
        requireCamera(session).run(SessionPriority.USER_PREVIEW) {
            when (this) {
                is FujiWifiSession -> resizedPreview(handle)
                is FujiUsbSession -> {
                    val info = describe(handle)
                    when (info.kind) {
                        MediaKind.JPG -> jpegPreview(info)
                        MediaKind.RAF -> rafPreview(info)
                        else -> thumbnail(handle)
                    }
                }
            }
        }

    suspend fun retainCatalogRequests(session: ConnectionState.Ready, visibleHandles: Set<UInt>?) {
        requireCamera(session).arbiter.retainCatalogRequests(visibleHandles)
    }

    suspend fun refreshCatalog(session: ConnectionState.Ready): List<UInt> {
        val camera = requireCamera(session)
        if (session.mode == TransportMode.USB) return camera.handles
        return camera.run(SessionPriority.CATALOG_LAZY) {
            (this as FujiWifiSession).refreshCatalog().asReversed().toList().also {
                camera.handles = it
                camera.catalogRevision++
                mutableHandles.value = it
            }
        }
    }

    internal fun requireCamera(session: ConnectionState.Ready): ReadyCamera =
        active.value?.takeIf { it.state.sessionId == session.sessionId && !it.broken.isCompleted }
            ?: throw ProtocolFailure(FailureReason.SESSION_LOST)

    private suspend fun replaceConnection(block: suspend () -> Unit) = lifecycle.withLock {
        connection?.cancelAndJoin()
        mutableState.value = restingState()
        connection = scope.launch {
            try {
                block()
            } catch (failure: ProtocolFailure) {
                mutableState.value = ConnectionState.Error(failure)
            } catch (_: android.database.SQLException) {
                mutableState.value = ConnectionState.Error(ProtocolFailure(FailureReason.STORAGE_IO))
            }
        }
    }

    private suspend fun holdReady(
        attempt: Attempt,
        key: String,
        mode: TransportMode,
        session: FujiCardSession,
        handles: List<UInt>,
        arbiter: SessionCommandArbiter,
        deviceInfo: PtpDeviceInfo? = null,
    ): Nothing {
        val profile = deviceInfo?.let(CameraCapabilityProfile::fromDeviceInfo) ?: session.profile
        val ready = ConnectionState.Ready(attempt.id, key, mode, profile, deviceInfo)
        val activeCamera = ReadyCamera(ready, session, arbiter, handles.asReversed().toList())
        try {
            mutableActive.value = activeCamera
            mutableHandles.value = activeCamera.handles
            attempt.move(ready)
            throw activeCamera.broken.await()
        } finally {
            mutableActive.value = null
            mutableHandles.value = emptyList()
            arbiter.shutdown()
        }
    }

    private inner class Attempt {
        val id: UUID = UUID.randomUUID()
        var wasReady = false
            private set
        private var stage: DiagnosticStage? = null
        private var started = clock.markNow()

        fun move(state: ConnectionState, failure: ProtocolFailure? = null) {
            if (state is ConnectionState.Ready) wasReady = true
            mutableState.value = state
            val previous = stage
            val next = state.stage()
            val ready = state as? ConnectionState.Ready
            if (diagnostics != null && (previous != null || next != null)) {
                val durationMs = started.elapsedNow().inWholeMicroseconds / 1_000.0
                scope.launch {
                    try {
                        if (previous != null) diagnostics.record(
                            id, previous, if (failure == null) DiagnosticKind.SUCCEEDED else DiagnosticKind.FAILED,
                            failure, durationMs,
                        )
                        if (next != null) diagnostics.record(
                            id, next,
                            when (state) {
                                is ConnectionState.Recovering -> DiagnosticKind.RECOVERING
                                is ConnectionState.Ready -> DiagnosticKind.SUCCEEDED
                                else -> DiagnosticKind.STARTED
                            },
                            failure,
                            device = DiagnosticDevice(ready?.profile?.model, ready?.profile?.firmwareVersion, romLabel),
                        )
                    } catch (_: android.database.SQLException) {
                        // Diagnostics must not change the connection outcome.
                    }
                }
            }
            stage = next
            started = clock.markNow()
        }
    }

    private fun ConnectionState.stage(): DiagnosticStage? = when (this) {
        ConnectionState.BleScanning -> DiagnosticStage.BLE_SCAN
        ConnectionState.BleConnecting -> DiagnosticStage.BLE_CONNECT
        ConnectionState.BlePairing -> DiagnosticStage.BLE_PAIR
        ConnectionState.WifiWaking -> DiagnosticStage.WIFI_WAKE
        ConnectionState.WifiJoining -> DiagnosticStage.WIFI_JOIN
        is ConnectionState.SessionOpening -> DiagnosticStage.SESSION_OPEN
        is ConnectionState.Ready -> DiagnosticStage.READY
        is ConnectionState.Recovering -> DiagnosticStage.RECOVERY
        else -> null
    }

    private fun ProtocolFailure.recoverableWifi(wasConnected: Boolean): Boolean =
        breaksSession || wasConnected && reason in setOf(
            FailureReason.BLE_CONNECT_FAILED, FailureReason.BLE_DISCONNECTED, FailureReason.AP_NOT_READY,
            FailureReason.WIFI_UNAVAILABLE, FailureReason.TCP_CONNECT_FAILED,
        )

    companion object {
        private const val MAX_WIFI_RECOVERIES = 3
    }
}

internal class ReadyCamera(
    val state: ConnectionState.Ready,
    private val session: FujiCardSession,
    val arbiter: SessionCommandArbiter,
    handles: List<UInt>,
) {
    val broken = CompletableDeferred<ProtocolFailure>()
    @Volatile var handles = handles
    @Volatile var catalogRevision = 0

    suspend fun <T> run(
        priority: SessionPriority,
        catalogHandle: UInt? = null,
        command: suspend FujiCardSession.() -> T,
    ): T = arbiter.submit(priority, catalogHandle) {
        if (broken.isCompleted) throw ProtocolFailure(FailureReason.SESSION_LOST)
        try {
            session.command()
        } catch (failure: ProtocolFailure) {
            if (failure.breaksSession) broken.complete(failure)
            throw failure
        }
    }
}

internal val ProtocolFailure.breaksSession: Boolean
    get() = reason in setOf(
        FailureReason.WIFI_LOST, FailureReason.TCP_DISCONNECTED, FailureReason.TCP_TIMEOUT, FailureReason.SESSION_LOST,
        FailureReason.USB_DISCONNECTED, FailureReason.USB_IO, FailureReason.BAD_PACKET,
    )
