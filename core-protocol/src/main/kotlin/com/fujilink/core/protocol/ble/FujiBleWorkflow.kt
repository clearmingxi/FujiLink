package com.fujilink.core.protocol.ble

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.firewall.ReadOnlyGattFirewall
import com.fujilink.core.protocol.ptp.u16
import com.fujilink.core.protocol.ptp.u16Bytes
import java.io.Closeable
import java.io.IOException
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class CameraWifiCredentials(
    val ssid: String,
    val passphrase: String?,
    val bssid: String?,
) {
    val hidden: Boolean get() = passphrase != null
    override fun toString(): String = "CameraWifiCredentials(redacted)"
}

class FujiBleWorkflow(
    transport: GattTransport,
    basicToken: ByteArray? = null,
    private val clientName: String = CLIENT_NAME,
) : Closeable {
    private val token = basicToken?.copyOf()
    private val gatt = ReadOnlyGattFirewall(transport, token)
    private val operations = Mutex()
    private var registered = false
    val secure: Boolean get() = gatt.has(FujiGatt.STATUS)

    suspend fun register() = operations.withLock {
        gattOperation {
            registered = false
            gatt.discoverServices()
            gatt.requestMtu(185)
            delay(300)

            when {
                secure -> {
                    val status = gatt.read(FujiGatt.STATUS)
                    if (status.size != 4) throw ProtocolFailure(FailureReason.BLE_GATT_FAILED)
                    val ack = status.copyOf()
                    ack[3] = 0x20
                    gatt.write(FujiGatt.STATUS, ack)
                }
                token != null && gatt.has(FujiGatt.PAIR_TOKEN) -> gatt.write(FujiGatt.PAIR_TOKEN, token)
                else -> throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)
            }

            gatt.write(FujiGatt.CLIENT_NAME, clientName.toByteArray(Charsets.UTF_8) + 0.toByte())
            for (characteristic in REGISTRATION_CCCDS) {
                if (!secure && !gatt.has(characteristic)) continue
                val mode = gatt.subscriptionMode(characteristic)
                    ?: throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)
                gatt.subscribe(characteristic, mode)
            }
            registered = true
        }
    }

    suspend fun wake(): CameraWifiCredentials = operations.withLock {
        gattOperation {
            check(registered) { "Register the GATT link before waking the camera AP" }
            val mode = gatt.subscriptionMode(FujiGatt.AP_STATE)
                ?: throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)
            gatt.subscribe(FujiGatt.AP_STATE, mode)
            val ssid = text(gatt.read(FujiGatt.SSID))
            val password = if (gatt.has(FujiGatt.PASSWORD)) text(gatt.read(FujiGatt.PASSWORD)) else null
            if (ssid.isBlank() || ssid.toByteArray().size > 32 ||
                (secure && (password == null || password.length != 20 || password.any { it !in ' '..'~' }))
            ) throw ProtocolFailure(FailureReason.BLE_GATT_FAILED)
            val bssid = if (gatt.has(FujiGatt.AP_ADDRESS)) decodeAddress(gatt.read(FujiGatt.AP_ADDRESS)) else null

            gatt.drain(FujiGatt.AP_STATE)
            for (attempt in 0..BUSY_BACKOFF_MS.size) {
                gatt.write(FujiGatt.LAUNCH, u16Bytes(3))
                if (awaitApReady()) {
                    delay(1_500)
                    return@gattOperation CameraWifiCredentials(ssid, password, bssid)
                }
                if (attempt < BUSY_BACKOFF_MS.size) delay(BUSY_BACKOFF_MS[attempt])
            }
            throw ProtocolFailure(FailureReason.AP_NOT_READY)
        }
    }

    private suspend fun awaitApReady(): Boolean {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val remaining = 12_000L - start.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) throw ProtocolFailure(FailureReason.AP_NOT_READY)
            val status = withTimeoutOrNull(remaining) { gatt.nextIndication(FujiGatt.AP_STATE, remaining) }
                ?: throw ProtocolFailure(FailureReason.AP_NOT_READY)
            val value = when (status.size) {
                1 -> status[0].toInt() and 0xff
                2 -> status.u16(0)
                else -> continue
            }
            when (value) {
                1, 0x8001, 0x8003 -> return true
                0, 0x8000 -> return false
            }
        }
    }

    private suspend inline fun <T> gattOperation(block: () -> T): T = try {
        block()
    } catch (failure: ProtocolFailure) {
        throw failure
    } catch (_: IOException) {
        throw ProtocolFailure(FailureReason.BLE_GATT_FAILED)
    }

    override fun close() = gatt.close()

    private fun decodeAddress(bytes: ByteArray): String? =
        if (bytes.size == 6) {
            bytes.joinToString(":") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        } else {
            text(bytes).replace('-', ':').takeIf(MAC::matches)
        }

    private fun text(bytes: ByteArray): String =
        String(bytes, 0, bytes.indexOf(0).let { if (it < 0) bytes.size else it }, Charsets.UTF_8)

    companion object {
        const val CLIENT_NAME = "FujiLink"
        private val MAC = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")
        private val REGISTRATION_CCCDS = listOf(FujiGatt.TRANSFER_STATE, FujiGatt.TIME_SYNC_REQUEST, FujiGatt.LOCATION_REQUEST)
        private val BUSY_BACKOFF_MS = longArrayOf(200L, 400L, 600L, 800L, 1_000L, 1_000L, 1_000L, 1_000L, 1_000L)
    }
}
