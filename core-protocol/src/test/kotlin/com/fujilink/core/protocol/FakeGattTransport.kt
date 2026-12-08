package com.fujilink.core.protocol

import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.ble.GattSubscription
import com.fujilink.core.protocol.ble.GattTransport
import java.util.UUID

internal class FakeGattTransport(private val nowMs: () -> Long = { 0L }) : GattTransport {
    val writes = mutableListOf<Pair<UUID, ByteArray>>()
    val subscriptions = mutableListOf<Pair<UUID, GattSubscription>>()
    val apStatus = ArrayDeque(listOf(byteArrayOf(1)))
    var secure = true
    var missingCharacteristic: UUID? = null
    var onClose: () -> Unit = {}
    var onReady: () -> Unit = {}
    var onOperation: ((String) -> Unit)? = null

    override suspend fun discoverServices() = record("discover")
    override suspend fun requestMtu(mtu: Int) = record("mtu=$mtu")

    override fun has(characteristic: UUID): Boolean = characteristic != missingCharacteristic && when (characteristic) {
        FujiGatt.STATUS, FujiGatt.PASSWORD -> secure
        FujiGatt.PAIR_TOKEN -> !secure
        else -> true
    }

    override fun subscriptionMode(characteristic: UUID): GattSubscription? {
        if (!has(characteristic)) return null
        return when (characteristic) {
            FujiGatt.AP_STATE, FujiGatt.TRANSFER_STATE -> GattSubscription.INDICATION
            FujiGatt.TIME_SYNC_REQUEST, FujiGatt.LOCATION_REQUEST -> GattSubscription.NOTIFICATION
            else -> null
        }
    }

    override suspend fun read(characteristic: UUID): ByteArray = when (characteristic) {
        FujiGatt.STATUS -> byteArrayOf(1, 2, 3, 4).also { record("status-read") }
        FujiGatt.SSID -> "synthetic-camera".toByteArray()
        FujiGatt.PASSWORD -> "t".repeat(20).toByteArray()
        FujiGatt.AP_ADDRESS -> byteArrayOf(2, 0, 0, 0, 0, 1)
        else -> error("unexpected GATT read")
    }

    override suspend fun write(characteristic: UUID, value: ByteArray) {
        record("write")
        writes += characteristic to value
    }

    override suspend fun subscribe(characteristic: UUID, mode: GattSubscription) {
        record("cccd")
        subscriptions += characteristic to mode
    }

    override fun drain(characteristic: UUID) = Unit

    override suspend fun nextIndication(characteristic: UUID, timeoutMs: Long): ByteArray? =
        apStatus.removeFirstOrNull()?.also { onReady() }

    override fun close() = onClose()

    private fun record(operation: String) {
        onOperation?.invoke("$operation@${nowMs()}")
    }
}
