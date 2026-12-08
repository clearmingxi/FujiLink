package com.fujilink.core.protocol.ptp

import com.fujilink.core.protocol.ble.CameraWifiCredentials
import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import java.io.Closeable
import java.io.IOException
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class WifiJoinRequest internal constructor(val credentials: CameraWifiCredentials) {
    val hidden: Boolean get() = credentials.hidden
    val internetCapability: Boolean get() = false
}

class WifiSocketRequest internal constructor(
    val host: String = FujiWifiSession.HOST,
    val port: Int = FujiWifiSession.PORT,
    val tcpNoDelay: Boolean = true,
    val receiveBufferBytes: Int = 4 * 1024 * 1024,
)

/** An associated camera network. On Android, open via Network.socketFactory and tune before connect. */
interface AssociatedCameraNetwork : Closeable {
    suspend fun openSocket(request: WifiSocketRequest): PtpByteTransport
}

/**
 * Owns a single BLE wake, local Wi-Fi association and PTP/IP session at a time.
 * The association adapter applies the hidden WPA2 credentials, handles Wi-Fi locks,
 * and releases its network callback on close or a failed association.
 */
class FujiWifiLink(
    private val openBle: suspend () -> FujiBleWorkflow,
    private val associate: suspend (WifiJoinRequest) -> AssociatedCameraNetwork,
    private val profile: CameraCapabilityProfile = CameraCapabilityProfile(),
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private val connection = Mutex()
    private var bleReleased: TimeMark? = null
    private var wifiReleased: TimeMark? = null

    /** A new invocation after a broken PTP session always wakes the AP through BLE again. */
    suspend fun <T> useSession(block: suspend FujiWifiSession.(List<UInt>) -> T): T =
        useSession({}, { command -> command() }, block)

    /** Lets the owner report AP wake and schedule idle heartbeats with its other ready-session work. */
    suspend fun <T> useSession(
        onWifiWaking: () -> Unit,
        runHeartbeat: suspend (suspend () -> Unit) -> Unit,
        block: suspend FujiWifiSession.(List<UInt>) -> T,
    ): T = connection.withLock {
        waitSince(bleReleased, 5_000)
        try {
            connectBle().use { ble ->
                ble.register()
                onWifiWaking()
                val credentials = ble.wake()
                waitSince(wifiReleased, 1_500)
                try {
                    join(WifiJoinRequest(credentials)).use { network ->
                        delay(300)
                        val session = FujiWifiSession(
                            openSocket(network),
                            profile,
                            clock = clock,
                            reopenTransport = { openSocket(network) },
                        )
                        session.runHeartbeat = runHeartbeat
                        session.useSession(block)
                    }
                } finally {
                    wifiReleased = clock.markNow()
                }
            }
        } finally {
            bleReleased = clock.markNow()
        }
    }

    private suspend fun connectBle(): FujiBleWorkflow = try {
        openBle()
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.BLE_CONNECT_FAILED)
    }

    private suspend fun join(request: WifiJoinRequest): AssociatedCameraNetwork = try {
        associate(request)
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
    }

    private suspend fun openSocket(network: AssociatedCameraNetwork): PtpByteTransport = try {
        network.openSocket(WifiSocketRequest())
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.TCP_CONNECT_FAILED)
    }

    private suspend fun waitSince(mark: TimeMark?, windowMs: Long) {
        if (mark != null) delay(windowMs - mark.elapsedNow().inWholeMilliseconds)
    }
}
