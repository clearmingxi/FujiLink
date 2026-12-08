package com.fujilink.data.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.ble.GattSubscription
import com.fujilink.core.protocol.ble.GattTransport
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

@SuppressLint("MissingPermission")
internal class AndroidGattTransport private constructor() : BluetoothGattCallback(), GattTransport {
    private enum class Operation(val code: Int) { READ(1), WRITE(2), DESCRIPTOR(3), DISCOVER(4), MTU(5) }
    private class Pending(val operation: Operation, val uuid: UUID?) {
        val result = CompletableDeferred<ByteArray>()
    }

    private val operations = Mutex()
    private val closed = AtomicBoolean()
    private val connected = CompletableDeferred<Unit>()
    private val pending = AtomicReference<Pending?>()
    private val apStates = Channel<ByteArray>(32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private lateinit var gatt: BluetoothGatt
    private var negotiatedMtu: Int? = null
    @Volatile var isConnected = false
        private set

    override suspend fun discoverServices() {
        // Discovery may be repeated on the same link. Only the current Android callback can complete it.
        transact(Operation.DISCOVER) { gatt.discoverServices() }
    }

    override suspend fun requestMtu(mtu: Int) {
        operations.withLock {
            // Android 14 negotiates MTU once for the physical link, including repeated registration.
            if (Build.VERSION.SDK_INT >= 34 && negotiatedMtu == mtu && isConnected) return
            transactLocked(Operation.MTU, null) { gatt.requestMtu(mtu) }
            negotiatedMtu = mtu
        }
    }

    override fun has(characteristic: UUID): Boolean = find(characteristic) != null

    override fun subscriptionMode(characteristic: UUID): GattSubscription? {
        val properties = find(characteristic)?.properties ?: return null
        return when {
            properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 -> GattSubscription.INDICATION
            properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 -> GattSubscription.NOTIFICATION
            else -> null
        }
    }

    override suspend fun read(characteristic: UUID): ByteArray = transact(Operation.READ, characteristic) {
        gatt.readCharacteristic(requireCharacteristic(characteristic))
    }

    @Suppress("DEPRECATION")
    override suspend fun write(characteristic: UUID, value: ByteArray) {
        transact(Operation.WRITE, characteristic) {
            val attribute = requireCharacteristic(characteristic)
            val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(attribute, value, type) == BluetoothStatusCodes.SUCCESS
            } else {
                attribute.value = value
                attribute.writeType = type
                gatt.writeCharacteristic(attribute)
            }
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun subscribe(characteristic: UUID, mode: GattSubscription) {
        transact(Operation.DESCRIPTOR, characteristic) {
            val attribute = requireCharacteristic(characteristic)
            val descriptor = attribute.getDescriptor(FujiGatt.CCCD)
                ?: throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)
            if (!gatt.setCharacteristicNotification(attribute, true)) return@transact false
            val value = byteArrayOf(mode.cccd.toByte(), 0)
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                gatt.writeDescriptor(descriptor)
            }
        }
    }

    override fun drain(characteristic: UUID) {
        require(characteristic == FujiGatt.AP_STATE)
        while (apStates.tryReceive().isSuccess) { /* Discard stale AP states. */ }
    }

    override suspend fun nextIndication(characteristic: UUID, timeoutMs: Long): ByteArray? {
        require(characteristic == FujiGatt.AP_STATE)
        return withTimeoutOrNull(timeoutMs) { apStates.receive() }
    }

    private fun find(uuid: UUID): BluetoothGattCharacteristic? = platform(FailureReason.BLE_GATT_FAILED) {
        gatt.getService(FujiGatt.FILE_SERVICE)?.getCharacteristic(uuid)
            ?: gatt.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) }
    }

    private fun requireCharacteristic(uuid: UUID): BluetoothGattCharacteristic =
        find(uuid) ?: throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)

    private suspend fun transact(operation: Operation, uuid: UUID? = null, issue: () -> Boolean): ByteArray =
        operations.withLock { transactLocked(operation, uuid, issue) }

    private suspend fun transactLocked(operation: Operation, uuid: UUID?, issue: () -> Boolean): ByteArray {
        if (closed.get() || !isConnected) throw ProtocolFailure(FailureReason.BLE_DISCONNECTED)
        val request = Pending(operation, uuid)
        pending.set(request)
        var issued = false
        try {
            if (!isConnected) throw ProtocolFailure(FailureReason.BLE_DISCONNECTED)
            issued = platform(FailureReason.BLE_GATT_FAILED, issue)
            if (!issued) throw ProtocolFailure(FailureReason.BLE_GATT_FAILED, gattOperation = operation.code)
            return withTimeoutOrNull(10_000L) { request.result.await() }
                ?: throw ProtocolFailure(FailureReason.BLE_GATT_FAILED, gattOperation = operation.code)
        } finally {
            pending.compareAndSet(request, null)
            // A timed-out request can still deliver a callback. Retire the link before accepting another.
            if (issued && !request.result.isCompleted) close()
        }
    }

    private fun received(op: Operation, uuid: UUID?, status: Int, value: ByteArray = byteArrayOf()) {
        val request = pending.get() ?: return
        if (op != request.operation || uuid != request.uuid) return
        if (status == BluetoothGatt.GATT_SUCCESS) request.result.complete(value.copyOf())
        else request.result.completeExceptionally(
            ProtocolFailure(FailureReason.BLE_GATT_FAILED, gattStatus = status, gattOperation = op.code),
        )
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (closed.get()) return
        if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
            isConnected = true
            connected.complete(Unit)
        } else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
            disconnected(status)
        }
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
        received(Operation.DISCOVER, null, status)

    override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) =
        received(Operation.MTU, null, status)

    override fun onCharacteristicRead(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
    ) = received(Operation.READ, characteristic.uuid, status, value)

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        received(Operation.READ, characteristic.uuid, status, characteristic.value ?: byteArrayOf())

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
        received(Operation.WRITE, characteristic.uuid, status)

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
        received(Operation.DESCRIPTOR, descriptor.characteristic.uuid, status)

    override fun onCharacteristicChanged(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray,
    ) {
        if (isConnected && characteristic.uuid == FujiGatt.AP_STATE) apStates.trySend(value.copyOf())
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        onCharacteristicChanged(gatt, characteristic, characteristic.value ?: byteArrayOf())
    }

    private fun disconnected(status: Int? = null) {
        isConnected = false
        connected.completeExceptionally(ProtocolFailure(FailureReason.BLE_CONNECT_FAILED, gattStatus = status))
        val failure = ProtocolFailure(FailureReason.BLE_DISCONNECTED, gattStatus = status)
        pending.get()?.result?.completeExceptionally(failure)
        apStates.close(failure)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        disconnected()
        if (::gatt.isInitialized) {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
        }
    }

    companion object {
        fun adapter(context: Context): BluetoothAdapter = platform(FailureReason.BLE_CONNECT_FAILED) {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            if (adapter?.isEnabled != true) throw ProtocolFailure(FailureReason.BLUETOOTH_OFF)
            adapter
        }

        fun cached(adapter: BluetoothAdapter, address: String, token: ByteArray?): BleTarget =
            platform(FailureReason.BLE_CONNECT_FAILED) {
                BleTarget(adapter.getRemoteDevice(address), token)
            }

        suspend fun connect(context: Context, device: BluetoothDevice): AndroidGattTransport {
            val link = AndroidGattTransport()
            try {
                link.gatt = platform(FailureReason.BLE_CONNECT_FAILED) {
                    device.connectGatt(context, false, link, BluetoothDevice.TRANSPORT_LE)
                        ?: throw ProtocolFailure(FailureReason.BLE_CONNECT_FAILED)
                }
                withTimeoutOrNull(15_000L) { link.connected.await() }
                    ?: throw ProtocolFailure(FailureReason.BLE_CONNECT_FAILED)
                return link
            } catch (failure: Throwable) {
                link.close()
                throw failure
            }
        }

        suspend fun scan(adapter: BluetoothAdapter): BleTarget {
            val scanner = platform(FailureReason.BLE_SCAN_TIMEOUT) {
                adapter.bluetoothLeScanner ?: throw ProtocolFailure(FailureReason.BLUETOOTH_OFF)
            }
            val result = CompletableDeferred<BleTarget>()
            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, sample: ScanResult) {
                    if (!sample.isConnectable) return
                    val record = sample.scanRecord ?: return
                    val data = record.getManufacturerSpecificData(FujiGatt.MANUFACTURER_ID)
                    when {
                        data?.firstOrNull() == 1.toByte() -> result.complete(BleTarget(sample.device, null))
                        data?.firstOrNull() == 2.toByte() && data.size >= 5 ->
                            result.complete(BleTarget(sample.device, data.copyOfRange(1, 5)))
                        record.serviceUuids?.any { it.uuid == FujiGatt.FILE_SERVICE } == true ->
                            result.complete(BleTarget(sample.device, null))
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    result.completeExceptionally(ProtocolFailure(FailureReason.BLE_SCAN_TIMEOUT, gattStatus = errorCode))
                }
            }
            val filters = listOf(
                ScanFilter.Builder().setManufacturerData(FujiGatt.MANUFACTURER_ID, byteArrayOf()).build(),
                ScanFilter.Builder().setServiceUuid(ParcelUuid(FujiGatt.FILE_SERVICE)).build(),
            )
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            try {
                platform(FailureReason.BLE_SCAN_TIMEOUT) { scanner.startScan(filters, settings, callback) }
                return withTimeoutOrNull(20_000L) { result.await() }
                    ?: throw ProtocolFailure(FailureReason.BLE_SCAN_TIMEOUT)
            } finally {
                runCatching { scanner.stopScan(callback) }
            }
        }

        suspend fun bond(device: BluetoothDevice) = platform(FailureReason.BLE_BOND_FAILED) {
            val bonded = withTimeoutOrNull(65_000L) {
                val initial = device.bondState
                if (initial == BluetoothDevice.BOND_BONDED) return@withTimeoutOrNull true
                if (initial != BluetoothDevice.BOND_BONDING && !device.createBond()) return@withTimeoutOrNull false
                var sawBonding = initial == BluetoothDevice.BOND_BONDING
                while (true) {
                    when (device.bondState) {
                        BluetoothDevice.BOND_BONDED -> break
                        BluetoothDevice.BOND_BONDING -> sawBonding = true
                        BluetoothDevice.BOND_NONE -> if (sawBonding) return@withTimeoutOrNull false
                    }
                    delay(250L)
                }
                true
            }
            if (bonded != true) throw ProtocolFailure(FailureReason.BLE_BOND_FAILED)
        }

        private inline fun <T> platform(reason: FailureReason, block: () -> T): T = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            throw ProtocolFailure(reason)
        } catch (_: IllegalArgumentException) {
            throw ProtocolFailure(reason)
        } catch (_: IllegalStateException) {
            throw ProtocolFailure(reason)
        }
    }
}

internal class BleTarget(val device: BluetoothDevice, val basicToken: ByteArray?)
