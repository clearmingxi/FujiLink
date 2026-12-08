package com.fujilink.core.protocol.firewall

import com.fujilink.core.protocol.ptp.MAX_PACKET_DATA
import com.fujilink.core.protocol.ptp.Op
import com.fujilink.core.protocol.ptp.Prop
import com.fujilink.core.protocol.ptp.smallUInt

object ReadOnlyPtpFirewall {
    private val readParamCounts = mapOf(
        Op.DEVICE_INFO to 0, Op.OPEN to 1, Op.CLOSE to 0,
        Op.STORAGE_IDS to 0, 0x1005 to 1, 0x1006 to 3, Op.HANDLES to 3,
        Op.INFO to 1, 0x1009 to 1, Op.THUMB to 1,
        Op.PROP_DESC to 1, Op.GET_PROP to 1, Op.PARTIAL to 3,
        0x9803 to 2, 0x9050 to 0, 0x9052 to 0, 0x9053 to 2,
        0x9054 to 1, 0x9055 to 1, 0x9056 to 1,
    )
    private val explicitDenials = setOf(
        0x100B, 0x100C, 0x100D, 0x100E, 0x100F, 0x1010, 0x1011, 0x1012, 0x1013, 0x1017,
        0x1019, 0x101A, 0x900C, 0x900D, 0x901D, 0x9040, 0x9041, 0x9042, 0x9051, 0x9804,
    )

    fun isAllowed(
        opcode: Int,
        params: List<UInt> = emptyList(),
        dataOut: ByteArray? = null,
        previousDf28: ByteArray? = null,
    ): Boolean {
        if (opcode in explicitDenials) return false
        if (opcode != Op.SET_PROP) {
            val count = readParamCounts[opcode] ?: return false
            if (params.size != count || dataOut != null) return false
            return when (opcode) {
                Op.OPEN -> params.single() == 1u
                Op.PROP_DESC -> params.single() <= 0xffffu && params.single() !in 0xD601u..0xD605u
                Op.GET_PROP -> params.single() <= 0xffffu
                Op.PARTIAL -> params[2] in 1u..MAX_PACKET_DATA.toUInt()
                else -> true
            }
        }
        if (params.size != 1 || dataOut == null || dataOut.size !in 1..4) return false
        return when (params.single()) {
            Prop.CLIENT_STATE -> dataOut.smallUInt() in setOf(2u, 20u)
            Prop.VIEW_VERSION -> previousDf28?.contentEquals(dataOut) == true
            Prop.COMPRESSION -> dataOut.smallUInt() <= 2u
            Prop.REAL_SIZE, Prop.RESIZE_RATE -> dataOut.smallUInt() <= 1u
            else -> false
        }
    }
}
