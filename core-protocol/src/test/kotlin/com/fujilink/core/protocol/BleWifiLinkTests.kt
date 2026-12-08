package com.fujilink.core.protocol

import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.ble.GattSubscription
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.profile.WifiObjectSizeLayout
import com.fujilink.core.protocol.ptp.AssociatedCameraNetwork
import com.fujilink.core.protocol.ptp.FujiWifiLink
import com.fujilink.core.protocol.ptp.FujiWifiSession
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.WifiSocketRequest
import com.fujilink.core.protocol.ptp.u16Bytes
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BleWifiLinkTests {
    @Test
    fun secureRegistrationWaitsAfterMtuAndSubscribesEachAdvertisedMode() = runTest {
        val operations = mutableListOf<String>()
        val adapter = FakeGattTransport { currentTime }.apply { onOperation = { operations += it } }
        val ble = FujiBleWorkflow(adapter)
        ble.register()
        assertEquals(listOf("discover@0", "mtu=185@0", "status-read@300"), operations.take(3))
        assertEquals(
            listOf(
                FujiGatt.TRANSFER_STATE to GattSubscription.INDICATION,
                FujiGatt.TIME_SYNC_REQUEST to GattSubscription.NOTIFICATION,
                FujiGatt.LOCATION_REQUEST to GattSubscription.NOTIFICATION,
            ),
            adapter.subscriptions,
        )
        assertEquals(listOf(FujiGatt.STATUS, FujiGatt.CLIENT_NAME), adapter.writes.map { it.first })
        assertContentEquals(byteArrayOf(1, 2, 3, 0x20), adapter.writes[0].second)
        assertContentEquals("FujiLink\u0000".toByteArray(), adapter.writes[1].second)

        adapter.apStatus.clear()
        adapter.apStatus.addAll(listOf(u16Bytes(0x8000), u16Bytes(0x8003)))
        val credentials = ble.wake()
        assertEquals(2_000L, currentTime)
        assertEquals("CameraWifiCredentials(redacted)", credentials.toString())
        assertTrue(credentials.hidden)
        assertTrue(credentials.bssid != null)
        assertEquals(FujiGatt.AP_STATE to GattSubscription.INDICATION, adapter.subscriptions.last())
        assertEquals(listOf(FujiGatt.LAUNCH, FujiGatt.LAUNCH), adapter.writes.takeLast(2).map { it.first })
        assertTrue(adapter.writes.takeLast(2).all { it.second.contentEquals(byteArrayOf(3, 0)) })
    }

    @Test
    fun wakeSurvivesMultiSecondInitialApBusyStateAndStillFailsWhenCameraStaysBusy() = runTest {
        val adapter = FakeGattTransport { currentTime }
        val ble = FujiBleWorkflow(adapter)
        ble.register()

        adapter.apStatus.clear()
        repeat(5) { adapter.apStatus.addLast(u16Bytes(0x8000)) }
        adapter.apStatus.addLast(u16Bytes(0x8001))
        val credentials = ble.wake()
        assertTrue(credentials.hidden)
        assertEquals(6, adapter.writes.count { it.first == FujiGatt.LAUNCH })
        assertEquals(300L + 200L + 400L + 600L + 800L + 1_000L + 1_500L, currentTime)

        val permanentlyBusy = FakeGattTransport { currentTime }.apply {
            apStatus.clear()
            repeat(12) { apStatus.addLast(u16Bytes(0x8000)) }
        }
        val failing = FujiBleWorkflow(permanentlyBusy)
        failing.register()
        val failure = assertFailsWith<ProtocolFailure> { failing.wake() }
        assertEquals(FailureReason.AP_NOT_READY, failure.reason)
        assertEquals(10, permanentlyBusy.writes.count { it.first == FujiGatt.LAUNCH })
    }

    @Test
    fun secureRegistrationFailsIfRequiredCccdIsMissingAndBasicProfileKeepsTokenFlow() = runTest {
        val secure = FakeGattTransport().apply { missingCharacteristic = FujiGatt.LOCATION_REQUEST }
        val error = assertFailsWith<ProtocolFailure> { FujiBleWorkflow(secure).register() }
        assertEquals(FailureReason.BLE_PROFILE_UNSUPPORTED, error.reason)
        assertEquals(FailureLayer.BLE, error.layer)

        val token = byteArrayOf(3, 5, 7, 9)
        val basic = FakeGattTransport().apply {
            this.secure = false
            missingCharacteristic = FujiGatt.LOCATION_REQUEST
        }
        val flow = FujiBleWorkflow(basic, token)
        flow.register()
        assertEquals(FujiGatt.PAIR_TOKEN, basic.writes.first().first)
        assertContentEquals(token, basic.writes.first().second)
        assertEquals(2, basic.subscriptions.size)
        assertFalse(flow.wake().hidden)
    }

    @Test
    fun wifiRoundsWaitForApRouteAndReleaseCooldownsAndWakeThroughBleAgainAfterDrop() = runTest {
        val bleOpens = mutableListOf<Long>()
        val bleCloses = mutableListOf<Long>()
        val apReady = mutableListOf<Long>()
        val wifiJoins = mutableListOf<Long>()
        val wifiCloses = mutableListOf<Long>()
        val sockets = mutableListOf<Long>()
        val first = FakeFujiCamera(faults = setOf(FakeFujiCamera.Fault.TCP_DROP))
        val second = FakeFujiCamera()
        val cameras = ArrayDeque(listOf(first, second))
        val link = FujiWifiLink(
            openBle = {
                bleOpens += currentTime
                FujiBleWorkflow(FakeGattTransport().apply {
                    onClose = { bleCloses += currentTime }
                    onReady = { apReady += currentTime }
                })
            },
            associate = { join ->
                wifiJoins += currentTime
                assertTrue(join.hidden)
                assertFalse(join.internetCapability)
                assertEquals(20, join.credentials.passphrase?.length)
                object : AssociatedCameraNetwork {
                    override suspend fun openSocket(request: WifiSocketRequest): PtpByteTransport {
                        sockets += currentTime
                        assertEquals("192.168.0.1", request.host)
                        assertEquals(55740, request.port)
                        assertTrue(request.tcpNoDelay)
                        assertEquals(4 * 1024 * 1024, request.receiveBufferBytes)
                        return cameras.removeFirst().connect()
                    }

                    override fun close() { wifiCloses += currentTime }
                }
            },
            clock = testScheduler.timeSource,
        )
        val failure = assertFailsWith<ProtocolFailure> {
            link.useSession { handles ->
                val handle = handles.single()
                startOriginalReads(handles)
                readPartial(handle, 512, 512)
            }
        }
        assertEquals(FailureReason.TCP_DISCONNECTED, failure.reason)
        assertEquals(1, sockets.size)
        link.useSession { assertEquals(listOf(FakeFujiCamera.HANDLE), it) }
        assertEquals(2, bleOpens.size)
        assertTrue(wifiJoins.zip(apReady).all { (join, ready) -> join - ready >= 1_500L })
        assertTrue(sockets.zip(wifiJoins).all { (socket, joined) -> socket - joined >= 300L })
        assertTrue(bleOpens.last() - bleCloses.first() >= 5_000L)
        assertTrue(wifiJoins.last() - wifiCloses.first() >= 1_500L)
        assertTrue(first.closed && second.closed)
    }

    @Test
    fun wifiAssociationFailureHasItsOwnLayerAndClosesBle() = runTest {
        var released = false
        val ble = FakeGattTransport().apply { onClose = { released = true } }
        val link = FujiWifiLink(
            openBle = { FujiBleWorkflow(ble) },
            associate = { throw IOException("fake network unavailable") },
            clock = testScheduler.timeSource,
        )
        val failure = assertFailsWith<ProtocolFailure> { link.useSession { error("no network expected") } }
        assertEquals(FailureLayer.WIFI, failure.layer)
        assertEquals(FailureReason.WIFI_UNAVAILABLE, failure.reason)
        assertTrue(released)
    }

    @Test
    fun wifiOwnerCanScheduleIdleHeartbeatAndObserveWakeAfterRegistration() = runTest {
        val camera = FakeFujiCamera(nowMs = { currentTime })
        val gatt = FakeGattTransport()
        val submitted = mutableListOf<Long>()
        val link = FujiWifiLink(
            openBle = { FujiBleWorkflow(gatt) },
            associate = {
                object : AssociatedCameraNetwork {
                    override suspend fun openSocket(request: WifiSocketRequest) = camera.connect()
                    override fun close() = Unit
                }
            },
            clock = testScheduler.timeSource,
        )
        link.useSession(onWifiWaking = {
            assertEquals(3, gatt.subscriptions.size)
            assertTrue(gatt.writes.none { it.first == FujiGatt.LAUNCH })
        }, runHeartbeat = { command ->
            submitted += currentTime
            delay(30)
            command()
        }) {
            val ready = currentTime
            delay(FujiWifiSession.KEEP_ALIVE_MS + 40)
            assertEquals(listOf(ready + FujiWifiSession.KEEP_ALIVE_MS), submitted)
            val polls = camera.commands.filter { it.opcode == 0x1015 && it.params == listOf(0xD212u) }
            assertEquals(ready + FujiWifiSession.KEEP_ALIVE_MS + 30, polls.last().atMs)
        }
    }

    @Test
    fun modelStoredByAndroidUsesTheSameSizeLayoutAsDeviceInfo() {
        val profile = CameraCapabilityProfile.forModel("fujiFilm X-T30 III", "1.10")
        assertEquals(WifiObjectSizeLayout.STANDARD, profile.wifiObjectSizeLayout)
        assertEquals("1.10", profile.firmwareVersion)
        assertEquals(WifiObjectSizeLayout.LEGACY_SENTINEL, CameraCapabilityProfile.forModel(null, null).wifiObjectSizeLayout)
    }
}
