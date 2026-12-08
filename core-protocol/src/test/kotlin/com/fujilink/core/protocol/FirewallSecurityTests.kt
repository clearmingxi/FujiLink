package com.fujilink.core.protocol

import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.ble.GattSubscription
import com.fujilink.core.protocol.ble.GattTransport
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.firewall.ReadOnlyGattFirewall
import com.fujilink.core.protocol.firewall.ReadOnlyPtpFirewall
import com.fujilink.core.protocol.ptp.MAX_PACKET_DATA
import com.fujilink.core.protocol.ptp.Op
import com.fujilink.core.protocol.ptp.Prop
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.PtpChannel
import com.fujilink.core.protocol.ptp.PTP_OK
import com.fujilink.core.protocol.ptp.ptpContainer
import com.fujilink.core.protocol.ptp.u16
import com.fujilink.core.protocol.ptp.u16Bytes
import com.fujilink.core.protocol.ptp.u32
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FirewallSecurityTests {
    @Test
    fun allUnknownOperationsAndMalformedReadShapesDefaultToDenied() {
        val reads = mapOf(
            0x1001 to 0, 0x1002 to 1, 0x1003 to 0, 0x1004 to 0, 0x1005 to 1, 0x1006 to 3,
            0x1007 to 3, 0x1008 to 1, 0x1009 to 1, 0x100A to 1, 0x1014 to 1, 0x1015 to 1,
            0x101B to 3, 0x9803 to 2, 0x9050 to 0, 0x9052 to 0, 0x9053 to 2,
            0x9054 to 1, 0x9055 to 1, 0x9056 to 1,
        )
        val arguments = (0..5).map { size -> List(size) { 1u } }
        for (opcode in 0..0xffff) {
            for (params in arguments) {
                assertEquals(
                    reads[opcode] == params.size,
                    ReadOnlyPtpFirewall.isAllowed(opcode, params),
                    "opcode=0x${opcode.toString(16)}, params=${params.size}",
                )
            }
        }
        for ((opcode, count) in reads) {
            assertFalse(ReadOnlyPtpFirewall.isAllowed(opcode, List(count) { 1u }, byteArrayOf()))
        }
        assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1002, listOf(2u)))
        assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1014, listOf(0x10000u)))
        assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1015, listOf(0x10000u)))
        assertFalse(ReadOnlyPtpFirewall.isAllowed(0x101B, listOf(1u, 0u, 0u)))
        assertFalse(ReadOnlyPtpFirewall.isAllowed(0x101B, listOf(1u, 0u, MAX_PACKET_DATA.toUInt() + 1u)))
    }

    @Test
    fun allProhibitedCommandsAreStoppedBeforeWritingToTransport() = runTest {
        val disallowed = (0x100B..0x1013).toList() + listOf(
            0x1017, 0x1019, 0x101A, 0x900C, 0x900D, 0x901D, 0x9040, 0x9041, 0x9042, 0x9051, 0x9804,
        )
        val transport = RecordingPtpTransport()
        val channel = PtpChannel(transport, 1u, TimeSource.Monotonic, wifi = true)
        for (opcode in disallowed) {
            for (count in 0..5) {
                val args = List(count) { 1u }
                assertFalse(ReadOnlyPtpFirewall.isAllowed(opcode, args))
                assertFalse(ReadOnlyPtpFirewall.isAllowed(opcode, args, u16Bytes(1)))
            }
            assertEquals(
                FailureReason.PTP_POLICY_BLOCKED,
                assertFailsWith<ProtocolFailure> { channel.transact(opcode, out = u16Bytes(1)) }.reason,
            )
        }
        for (property in 0xD601u..0xD605u) {
            assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1014, listOf(property)))
            assertEquals(
                FailureLayer.TCP_PTP,
                assertFailsWith<ProtocolFailure> { channel.transact(Op.PROP_DESC, listOf(property)) }.layer,
            )
        }
        assertTrue(transport.writes.isEmpty())
        channel.transact(Op.DEVICE_INFO)
        assertEquals(1u, transport.writes.single().u32(8))
    }

    @Test
    fun onlyWhitelistedSessionPropertiesAndFreshEchoCanBeSet() {
        val allowedValues = mapOf(
            0xDF01u to setOf(2, 20), 0xD226u to setOf(0, 1, 2), 0xD227u to setOf(0, 1), 0xD22Eu to setOf(0, 1),
        )
        for (property in 0u..0xffffu) {
            assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1016, listOf(property), u16Bytes(255)))
            if (property !in allowedValues) {
                assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1016, listOf(property), u16Bytes(1)))
            }
        }
        for ((property, allowed) in allowedValues) {
            for (value in 0..255) {
                assertEquals(value in allowed, ReadOnlyPtpFirewall.isAllowed(0x1016, listOf(property), u16Bytes(value)))
            }
            assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1016, listOf(property), ByteArray(5)))
            assertFalse(ReadOnlyPtpFirewall.isAllowed(0x1016, listOf(property), byteArrayOf()))
        }
    }

    @Test
    fun viewVersionEchoIsSingleUseAndInvalidatedByOtherTransactions() = runTest {
        val transport = RecordingPtpTransport()
        val channel = PtpChannel(transport, 1u, TimeSource.Monotonic, wifi = true)
        val version = listOf(Prop.VIEW_VERSION)
        assertFailsWith<ProtocolFailure> { channel.transact(Op.SET_PROP, version, u16Bytes(3)) }
        channel.transact(Op.GET_PROP, version)
        assertFailsWith<ProtocolFailure> { channel.transact(Op.SET_PROP, version, byteArrayOf(3)) }
        channel.transact(Op.SET_PROP, version, u16Bytes(3))
        assertFailsWith<ProtocolFailure> { channel.transact(Op.SET_PROP, version, u16Bytes(3)) }

        channel.transact(Op.GET_PROP, version)
        channel.transact(Op.GET_PROP, listOf(Prop.EVENTS))
        assertFailsWith<ProtocolFailure> { channel.transact(Op.SET_PROP, version, u16Bytes(3)) }
        assertEquals(listOf(Op.GET_PROP, Op.SET_PROP, Op.GET_PROP, Op.GET_PROP), transport.writes.map { it.u16(6) })
    }

    @Test
    fun launchStatusAndCccdAreRestrictedToTheImageTransferHandshake() {
        val status = byteArrayOf(1, 2, 3, 4)
        val token = byteArrayOf(7, 1, 1, 2)
        for (value in 0..0xffff) {
            assertEquals(value == 3, ReadOnlyGattFirewall.isAllowed(FujiGatt.LAUNCH, u16Bytes(value)))
        }
        assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.LAUNCH, byteArrayOf(3)))
        assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.LAUNCH, byteArrayOf(3, 0, 0)))
        for (value in 0..255) {
            assertEquals(
                value == 0x20,
                ReadOnlyGattFirewall.isAllowed(FujiGatt.STATUS, byteArrayOf(1, 2, 3, value.toByte()), status),
            )
        }
        assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.STATUS, byteArrayOf(9, 2, 3, 0x20), status))
        assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.STATUS, byteArrayOf(1, 2, 3, 0x20)))
        assertTrue(ReadOnlyGattFirewall.isAllowed(FujiGatt.PAIR_TOKEN, token, advertisedToken = token))
        assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.PAIR_TOKEN, token))
        assertTrue(ReadOnlyGattFirewall.isAllowed(FujiGatt.CLIENT_NAME, "FujiLink\u0000".toByteArray()))
        for (name in listOf("FujiLink".toByteArray(), "Fuji\u0000Link\u0000".toByteArray(), ByteArray(31), byteArrayOf(-1, 0))) {
            assertFalse(ReadOnlyGattFirewall.isAllowed(FujiGatt.CLIENT_NAME, name))
        }
        val readOnly = listOf(
            FujiGatt.SSID, FujiGatt.PASSWORD, FujiGatt.AP_ADDRESS, FujiGatt.CCCD,
            FujiGatt.TIME_SYNC_REQUEST, FujiGatt.LOCATION_REQUEST,
            UUID.fromString("8b5ecf55-fc6b-40d0-b4c1-76f64e5453c7"),
            UUID.fromString("7fcf49c6-4ff0-4777-a03d-1a79166af7a8"),
        )
        for (characteristic in readOnly) {
            assertFalse(ReadOnlyGattFirewall.isAllowed(characteristic, u16Bytes(3)))
        }
        for (characteristic in listOf(FujiGatt.AP_STATE, FujiGatt.TRANSFER_STATE, FujiGatt.TIME_SYNC_REQUEST, FujiGatt.LOCATION_REQUEST)) {
            for (mode in 0..3) {
                assertEquals(
                    mode in 1..2,
                    ReadOnlyGattFirewall.isAllowedDescriptor(characteristic, FujiGatt.CCCD, u16Bytes(mode)),
                )
            }
            assertFalse(ReadOnlyGattFirewall.isAllowedDescriptor(characteristic, FujiGatt.LAUNCH, u16Bytes(1)))
        }
        assertFalse(ReadOnlyGattFirewall.isAllowedDescriptor(FujiGatt.PASSWORD, FujiGatt.CCCD, u16Bytes(2)))
    }

    @Test
    fun deniedGattOperationsNeverReachTheAdapterAndStatusCannotBeReplayed() = runTest {
        val raw = FakeGattTransport()
        val firewall = ReadOnlyGattFirewall(raw)
        val status = byteArrayOf(1, 2, 3, 0x20)
        for ((uuid, bytes) in listOf(FujiGatt.LAUNCH to u16Bytes(4), FujiGatt.STATUS to status)) {
            val failure = assertFailsWith<ProtocolFailure> { firewall.write(uuid, bytes) }
            assertEquals(FailureReason.GATT_POLICY_BLOCKED, failure.reason)
            assertEquals(FailureLayer.BLE, failure.layer)
        }
        assertFailsWith<ProtocolFailure> { firewall.subscribe(FujiGatt.PASSWORD, GattSubscription.INDICATION) }
        assertTrue(raw.writes.isEmpty())
        assertTrue(raw.subscriptions.isEmpty())

        val read = firewall.read(FujiGatt.STATUS)
        read[0] = 99
        firewall.write(FujiGatt.STATUS, status)
        assertFailsWith<ProtocolFailure> { firewall.write(FujiGatt.STATUS, status) }
        assertContentEquals(status, raw.writes.single().second)
    }

    private class RecordingPtpTransport : PtpByteTransport {
        val writes = mutableListOf<ByteArray>()
        private var pending = byteArrayOf()

        override suspend fun writeAll(bytes: ByteArray, timeoutMs: Int) {
            writes += bytes
            val opcode = bytes.u16(6)
            val tid = bytes.u32(8)
            val data = if (opcode == Op.GET_PROP) ptpContainer(2, opcode, tid, u16Bytes(3)) else byteArrayOf()
            pending = data + ptpContainer(3, PTP_OK, tid)
        }

        override suspend fun readExact(length: Int, timeoutMs: Int, onReceive: (Long) -> Unit): ByteArray =
            pending.copyOfRange(0, length).also { pending = pending.copyOfRange(length, pending.size) }

        override fun close() = Unit
    }
}
