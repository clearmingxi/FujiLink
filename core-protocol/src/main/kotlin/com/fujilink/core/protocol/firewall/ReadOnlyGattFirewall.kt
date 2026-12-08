package com.fujilink.core.protocol.firewall

import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.ble.GattSubscription
import com.fujilink.core.protocol.ble.GattTransport
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.ptp.u16Bytes
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ReadOnlyGattFirewall(
    private val inner: GattTransport,
    advertisedToken: ByteArray? = null,
) : GattTransport by inner {
    private val token = advertisedToken?.copyOf()
    private val access = Mutex()
    private var statusRead: ByteArray? = null

    override suspend fun discoverServices() = access.withLock {
        statusRead = null
        inner.discoverServices()
    }

    override suspend fun read(characteristic: UUID): ByteArray = access.withLock {
        if (characteristic == FujiGatt.STATUS) statusRead = null
        inner.read(characteristic).also {
            if (characteristic == FujiGatt.STATUS) statusRead = it.copyOf()
        }
    }

    override suspend fun write(characteristic: UUID, value: ByteArray) = access.withLock {
        val payload = value.copyOf()
        if (!isAllowed(characteristic, payload, statusRead, token)) {
            throw ProtocolFailure(FailureReason.GATT_POLICY_BLOCKED)
        }
        if (characteristic == FujiGatt.STATUS) statusRead = null
        inner.write(characteristic, payload)
    }

    override suspend fun subscribe(characteristic: UUID, mode: GattSubscription) = access.withLock {
        if (!isAllowedDescriptor(characteristic, FujiGatt.CCCD, u16Bytes(mode.cccd))) {
            throw ProtocolFailure(FailureReason.GATT_POLICY_BLOCKED)
        }
        inner.subscribe(characteristic, mode)
    }

    companion object {
        fun isAllowed(
            characteristic: UUID,
            value: ByteArray,
            statusRead: ByteArray? = null,
            advertisedToken: ByteArray? = null,
        ): Boolean = when (characteristic) {
            FujiGatt.PAIR_TOKEN -> value.size == 4 && advertisedToken?.contentEquals(value) == true
            FujiGatt.STATUS -> value.size == 4 && statusRead?.size == 4 &&
                (0..2).all { value[it] == statusRead[it] } && value[3] == 0x20.toByte()
            FujiGatt.CLIENT_NAME -> isClientName(value)
            FujiGatt.LAUNCH -> value.contentEquals(u16Bytes(3))
            else -> false
        }

        fun isAllowedDescriptor(characteristic: UUID, descriptor: UUID, value: ByteArray): Boolean =
            FujiGatt.canSubscribe(characteristic) && descriptor == FujiGatt.CCCD &&
                (value.contentEquals(u16Bytes(1)) || value.contentEquals(u16Bytes(2)))

        private fun isClientName(value: ByteArray): Boolean {
            if (value.size !in 2..30 || value.last() != 0.toByte() ||
                (0 until value.lastIndex).any { value[it] == 0.toByte() }
            ) return false
            return try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value, 0, value.lastIndex)).isNotEmpty()
            } catch (_: CharacterCodingException) {
                false
            }
        }
    }
}
