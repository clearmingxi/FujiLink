package com.fujilink.data.transport

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.AssociatedCameraNetwork
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.WifiJoinRequest
import com.fujilink.core.protocol.ptp.WifiSocketRequest
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@SuppressLint("MissingPermission")
internal class AndroidWifiConnector(private val context: Context) {
    private val requested = AtomicBoolean()
    @Volatile private var releasedAt: TimeMark? = null

    suspend fun join(join: WifiJoinRequest): AssociatedCameraNetwork {
        val wifi = context.getSystemService(WifiManager::class.java) ?: throw ProtocolFailure(FailureReason.WIFI_OFF)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
        if (!requested.compareAndSet(false, true)) throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
        var lease: WifiLease? = null
        var locks: AndroidWifiLocks? = null
        try {
            releasedAt?.let { delay(1_500 - it.elapsedNow().inWholeMilliseconds) }
            if (!wifi.isWifiEnabled) throw ProtocolFailure(FailureReason.WIFI_OFF)
            val passphrase = join.credentials.passphrase ?: throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(join.credentials.ssid)
                .setIsHiddenSsid(true)
                .setWpa2Passphrase(passphrase)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()
            locks = AndroidWifiLocks.connection(context)
            lease = WifiLease(connectivity, locks) {
                releasedAt = TimeSource.Monotonic.markNow()
                requested.set(false)
            }
            val diagnostic = if (Build.VERSION.SDK_INT >= 34) {
                LocalConnectionDiagnostic(wifi, context.mainExecutor, specifier)
            } else null
            diagnostic.use {
                try {
                    lease.request(request)
                } catch (failure: ProtocolFailure) {
                    if (failure.reason != FailureReason.WIFI_UNAVAILABLE) throw failure
                    val status = if (Build.VERSION.SDK_INT >= 34) diagnostic?.awaitFailure() else null
                    if (status == null) throw failure
                    throw ProtocolFailure(failure.reason, wifiFailureStatus = status)
                }
            }
            return lease
        } catch (error: Throwable) {
            if (lease != null) lease.close() else {
                locks?.close()
                requested.set(false)
            }
            when (error) {
                is CancellationException -> throw error
                is RuntimeException -> throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
                else -> throw error
            }
        }
    }
}

@RequiresApi(34)
@SuppressLint("MissingPermission")
private class LocalConnectionDiagnostic(
    private val wifi: WifiManager,
    executor: Executor,
    specifier: WifiNetworkSpecifier,
) : Closeable {
    private val status = CompletableDeferred<Int>()
    private val listener = WifiManager.LocalOnlyConnectionFailureListener { failed, reason ->
        if (failed == specifier) status.complete(reason)
    }

    init {
        wifi.addLocalOnlyConnectionFailureListener(executor, listener)
    }

    suspend fun awaitFailure(): Int? = withTimeoutOrNull(750L) { status.await() }

    override fun close() {
        runCatching { wifi.removeLocalOnlyConnectionFailureListener(listener) }
    }
}

@SuppressLint("MissingPermission")
private class WifiLease(
    private val connectivity: ConnectivityManager,
    private val locks: AndroidWifiLocks,
    private val released: () -> Unit,
) : AssociatedCameraNetwork {
    private val available = CompletableDeferred<Network>()
    private val monitor = Any()
    private var registered = false
    private var closed = false
    private var lost = false
    private var activeNetwork: Network? = null
    private var cameraSocket: Socket? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(monitor) {
                if (closed || activeNetwork != null) return
                activeNetwork = network
                available.complete(network)
            }
        }

        override fun onUnavailable() {
            available.completeExceptionally(ProtocolFailure(FailureReason.WIFI_UNAVAILABLE))
        }

        override fun onLost(network: Network) {
            val current = synchronized(monitor) {
                if (closed || network != activeNetwork) return
                lost = true
                cameraSocket
            }
            runCatching { current?.close() }
        }
    }

    suspend fun request(request: NetworkRequest) {
        connectivity.requestNetwork(request, callback, 30_000)
        registered = true
        withTimeoutOrNull(31_000L) { available.await() } ?: throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
    }

    override suspend fun openSocket(request: WifiSocketRequest): PtpByteTransport {
        val network = available.await()
        var socket: Socket? = null
        var handedOff = false
        try {
            return withContext(Dispatchers.IO) {
                val next = network.socketFactory.createSocket().also { socket = it }
                val previous = synchronized(monitor) {
                    if (closed || lost) throw ProtocolFailure(FailureReason.WIFI_LOST)
                    cameraSocket.also { cameraSocket = next }
                }
                runCatching { previous?.close() }
                next.tcpNoDelay = request.tcpNoDelay
                next.receiveBufferSize = request.receiveBufferBytes
                next.connect(InetSocketAddress(request.host, request.port), 8_000)
                SocketPtpByteTransport(next, ::disconnectReason)
            }.also { handedOff = true }
        } catch (failure: ProtocolFailure) {
            throw failure
        } catch (_: IOException) {
            val reason = disconnectReason()
            throw ProtocolFailure(if (reason == FailureReason.WIFI_LOST) reason else FailureReason.TCP_CONNECT_FAILED)
        } catch (_: SecurityException) {
            throw ProtocolFailure(FailureReason.TCP_CONNECT_FAILED)
        } finally {
            if (!handedOff) runCatching { socket?.close() }
        }
    }

    private fun disconnectReason(): FailureReason = synchronized(monitor) {
        if (lost) FailureReason.WIFI_LOST else FailureReason.TCP_DISCONNECTED
    }

    override fun close() {
        val socket = synchronized(monitor) {
            if (closed) return
            closed = true
            cameraSocket.also { cameraSocket = null }
        }
        try {
            runCatching { socket?.close() }
            if (registered) runCatching { connectivity.unregisterNetworkCallback(callback) }
        } finally {
            locks.close()
            released()
        }
    }
}

private class SocketPtpByteTransport(
    private val socket: Socket,
    private val disconnectReason: () -> FailureReason,
) : PtpByteTransport {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()

    override val localIpv4: UInt
        get() = socket.localAddress.address.takeIf { it.size == 4 }
            ?.fold(0u) { address, byte -> (address shl 8) or (byte.toUInt() and 0xffu) } ?: 0u

    override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) = coroutineScope {
        val timedOut = AtomicBoolean()
        // SO_TIMEOUT applies to reads. Closing a stalled socket bounds a blocking write.
        val deadline = launch {
            delay(timeoutMs.toLong())
            timedOut.set(true)
            runCatching { socket.close() }
        }
        try {
            withContext(Dispatchers.IO) {
                output.write(bytes)
                output.flush()
            }
        } catch (_: IOException) {
            throw ProtocolFailure(if (timedOut.get()) FailureReason.TCP_TIMEOUT else disconnectReason())
        } finally {
            deadline.cancel()
        }
    }

    override suspend fun readExact(length: Int, timeoutMs: Int, onReceive: (Long) -> Unit): ByteArray =
        withContext(Dispatchers.IO) {
            val result = ByteArray(length)
            val started = TimeSource.Monotonic.markNow()
            var offset = 0
            try {
                while (offset < length) {
                    currentCoroutineContext().ensureActive()
                    val remaining = timeoutMs - started.elapsedNow().inWholeMilliseconds
                    if (remaining <= 0) throw ProtocolFailure(FailureReason.TCP_TIMEOUT)
                    socket.soTimeout = remaining.toInt()
                    val count = input.read(result, offset, length - offset)
                    if (count < 0) throw ProtocolFailure(disconnectReason())
                    if (count > 0) onReceive(System.nanoTime())
                    offset += count
                }
            } catch (failure: ProtocolFailure) {
                throw failure
            } catch (_: SocketTimeoutException) {
                throw ProtocolFailure(FailureReason.TCP_TIMEOUT)
            } catch (_: IOException) {
                throw ProtocolFailure(disconnectReason())
            }
            result
        }

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
            throw ProtocolFailure(disconnectReason())
        }
    }
}
