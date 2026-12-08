package com.fujilink.data.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.hardware.usb.UsbDevice
import android.util.Base64
import com.fujilink.core.protocol.ble.FujiBleWorkflow
import com.fujilink.core.protocol.ble.FujiGatt
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.core.protocol.profile.CameraCapabilityProfile
import com.fujilink.core.protocol.ptp.AssociatedCameraNetwork
import com.fujilink.core.protocol.ptp.FujiWifiLink
import com.fujilink.core.protocol.ptp.PtpByteTransport
import com.fujilink.core.protocol.ptp.UsbBulkPtpTransport
import com.fujilink.core.protocol.ptp.WifiSocketRequest
import com.fujilink.data.coordinator.ConnectionCoordinator
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.CameraProfile
import com.fujilink.data.db.CameraProfileDao
import com.fujilink.data.diag.RedactionGuard

@SuppressLint("MissingPermission")
internal class AndroidCameraConnections(
    private val context: Context,
    private val coordinator: ConnectionCoordinator,
    private val profiles: CameraProfileDao,
) {
    private val wifi = AndroidWifiConnector(context)

    suspend fun connectWifi(profile: CameraProfile) {
        var address = profile.bleAddress
        var model = profile.modelName
        var token = profile.basicTokenBase64?.let { encoded ->
            try {
                Base64.decode(encoded, Base64.NO_WRAP)
            } catch (_: IllegalArgumentException) {
                throw ProtocolFailure(FailureReason.BLE_PROFILE_UNSUPPORTED)
            }
        }
        var registered: FujiBleWorkflow? = null
        coordinator.connectWifi(
            profile.cameraKey,
            buildLink = { report ->
                FujiWifiLink(
                    openBle = {
                        val adapter = AndroidGattTransport.adapter(context)
                        val cachedAddress = address
                        val target = if (cachedAddress == null) {
                            report(ConnectionState.BleScanning)
                            AndroidGattTransport.scan(adapter)
                        } else AndroidGattTransport.cached(adapter, cachedAddress, token)
                        openBle(target, report).also { workflow ->
                            registered = workflow
                            if (model == null) {
                                model = try {
                                    target.device.name?.let(RedactionGuard::model)
                                } catch (_: SecurityException) {
                                    null
                                }
                            }
                            // Recovery stays pinned to the same camera even if its first PTP open fails.
                            address = target.device.address
                            token = target.basicToken
                        }
                    },
                    associate = { request ->
                        report(ConnectionState.WifiJoining)
                        // Registration succeeded. Keep the address even if this association later fails.
                        profiles.save(CameraProfile(
                            cameraKey = profile.cameraKey,
                            displayName = model ?: profile.displayName,
                            modelName = model,
                            firmwareVersion = profile.firmwareVersion,
                            bleAddress = address,
                            basicTokenBase64 = token?.let { Base64.encodeToString(it, Base64.NO_WRAP) },
                            secureBle = registered?.secure == true,
                            lastConnectedAt = System.currentTimeMillis(),
                        ))
                        val lease = wifi.join(request)
                        object : AssociatedCameraNetwork by lease {
                            override suspend fun openSocket(request: WifiSocketRequest): PtpByteTransport {
                                report(ConnectionState.SessionOpening(TransportMode.WIFI))
                                return lease.openSocket(request)
                            }
                        }
                    },
                    profile = CameraCapabilityProfile.forModel(profile.modelName, profile.firmwareVersion),
                )
            },
        )
    }

    private suspend fun openBle(target: BleTarget, report: (ConnectionState) -> Unit): FujiBleWorkflow {
        report(ConnectionState.BleConnecting)
        var link = AndroidGattTransport.connect(context, target.device)
        try {
            if (target.device.bondState != BluetoothDevice.BOND_BONDED) {
                // An advertised legacy token can coexist with a secure GATT profile.
                val secure = if (target.basicToken == null) true else {
                    link.discoverServices()
                    link.has(FujiGatt.STATUS)
                }
                if (secure) {
                    report(ConnectionState.BlePairing)
                    AndroidGattTransport.bond(target.device)
                    if (!link.isConnected) {
                        link.close()
                        report(ConnectionState.BleConnecting)
                        link = AndroidGattTransport.connect(context, target.device)
                    }
                }
            }
            return FujiBleWorkflow(link, target.basicToken)
        } catch (_: SecurityException) {
            link.close()
            throw ProtocolFailure(FailureReason.BLE_CONNECT_FAILED)
        } catch (failure: Throwable) {
            link.close()
            throw failure
        }
    }

    suspend fun connectUsb(profile: CameraProfile, device: UsbDevice) = coordinator.connectUsb(
        profile.cameraKey,
        openTransport = { UsbBulkPtpTransport(AndroidUsbTransport.open(context, device)) },
        remember = { info ->
            profiles.save(CameraProfile(
                cameraKey = profile.cameraKey,
                displayName = info?.model ?: profile.displayName,
                modelName = info?.model ?: profile.modelName,
                firmwareVersion = info?.firmwareVersion ?: profile.firmwareVersion,
                bleAddress = profile.bleAddress,
                basicTokenBase64 = profile.basicTokenBase64,
                secureBle = profile.secureBle,
                lastConnectedAt = System.currentTimeMillis(),
            ))
        },
    )
}
