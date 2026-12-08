package com.fujilink.core.protocol.ble

import java.io.Closeable
import java.util.UUID

enum class GattSubscription(val cccd: Int) { NOTIFICATION(1), INDICATION(2) }

/** An OS-connected GATT link. Pairing and platform callbacks are owned by the adapter. */
interface GattTransport : Closeable {
    suspend fun discoverServices()
    suspend fun requestMtu(mtu: Int)
    fun has(characteristic: UUID): Boolean
    fun subscriptionMode(characteristic: UUID): GattSubscription?
    suspend fun read(characteristic: UUID): ByteArray
    suspend fun write(characteristic: UUID, value: ByteArray)
    suspend fun subscribe(characteristic: UUID, mode: GattSubscription)
    fun drain(characteristic: UUID)
    suspend fun nextIndication(characteristic: UUID, timeoutMs: Long): ByteArray?
}
