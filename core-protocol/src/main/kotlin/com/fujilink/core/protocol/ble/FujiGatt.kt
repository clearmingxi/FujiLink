package com.fujilink.core.protocol.ble

import java.util.UUID

object FujiGatt {
    const val MANUFACTURER_ID = 0x04D8
    val FILE_SERVICE: UUID = UUID.fromString("af854c2e-b214-458e-97e2-912c4ecf2cb8")
    val STATUS: UUID = UUID.fromString("f557d96b-8284-4667-8793-b971c1deca2a")
    val PAIR_TOKEN: UUID = UUID.fromString("aba356eb-9633-4e60-b73f-f52516dbd671")
    val CLIENT_NAME: UUID = UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")
    val AP_STATE: UUID = UUID.fromString("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
    val LAUNCH: UUID = UUID.fromString("600655e6-3637-42f1-8fb2-44efc5c63b13")
    val SSID: UUID = UUID.fromString("bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4")
    val PASSWORD: UUID = UUID.fromString("e809256a-915c-4967-92e8-53b7d4cad213")
    val AP_ADDRESS: UUID = UUID.fromString("49a12959-dfaa-4eb2-89ce-62548ad948f3")
    val TRANSFER_STATE: UUID = UUID.fromString("bd17ba04-b76b-4892-a545-b73ba1f74dae")
    val TIME_SYNC_REQUEST: UUID = UUID.fromString("f9150137-5d40-4801-a8dc-f7fc5b01da50")
    val LOCATION_REQUEST: UUID = UUID.fromString("ad06c7b7-f41a-46f4-a29a-712055319122")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    internal fun canSubscribe(characteristic: UUID): Boolean = when (characteristic) {
        AP_STATE, TRANSFER_STATE, TIME_SYNC_REQUEST, LOCATION_REQUEST -> true
        else -> false
    }
}
