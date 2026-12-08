package com.fujilink.data.transport

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import java.io.Closeable

@Suppress("DEPRECATION")
internal class AndroidWifiLocks private constructor(
    private val wifiLock: WifiManager.WifiLock,
    private val wakeLock: PowerManager.WakeLock? = null,
) : Closeable {
    override fun close() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        runCatching { if (wifiLock.isHeld) wifiLock.release() }
    }

    companion object {
        fun connection(context: Context): AndroidWifiLocks =
            acquire(context, WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FujiLink:connection", false)

        fun transfer(context: Context): AndroidWifiLocks =
            acquire(context, WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "FujiLink:transfer", true)

        @SuppressLint("MissingPermission")
        private fun acquire(context: Context, mode: Int, tag: String, keepCpuAwake: Boolean): AndroidWifiLocks {
            try {
                val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
                    ?: throw ProtocolFailure(FailureReason.WIFI_OFF)
                val lock = wifi.createWifiLock(mode, tag).apply { setReferenceCounted(false) }
                val wake = if (keepCpuAwake) {
                    val power = context.getSystemService(PowerManager::class.java)
                        ?: throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
                    power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false) }
                } else null
                return AndroidWifiLocks(lock, wake).also { locks ->
                    try {
                        lock.acquire()
                        wake?.acquire(8 * 60_000L)
                    } catch (failure: RuntimeException) {
                        locks.close()
                        throw failure
                    }
                }
            } catch (_: SecurityException) {
                throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
            } catch (_: IllegalStateException) {
                throw ProtocolFailure(FailureReason.WIFI_UNAVAILABLE)
            }
        }
    }
}
