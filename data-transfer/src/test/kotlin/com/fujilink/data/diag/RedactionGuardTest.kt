package com.fujilink.data.diag

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedactionGuardTest {
    @Test
    fun labelledAndBareCredentialsDoNotSurviveRedaction() {
        val mac = "02:13:24:35:46:57"
        val bssid = "12-23-34-45-56-67"
        val dotted = "12ab.34cd.56ef"
        val ssid = "FUJIFILM-X-T30 III-AZ7P6C42"
        val suffix = "AZ7P6C42"
        val password = "T6w!9Xaz#k47Vq&Q7p$%"
        val serial = "6DA2A81529"
        val gps = "+29.650991, -113.981267"
        val samples = listOf(
            "BLE $mac; bssid=$bssid; dot $dotted",
            "wifi $ssid",
            """{"ssid":"$ssid","password":"$password","serial_number":"$serial","gps":"$gps"}""",
            "AP $password; camera $serial; at $gps",
            "location: $gps\nserial: $serial\npassphrase=$password",
        )

        assertTrue(password.length == 20)
        for (sample in samples) {
            val clean = RedactionGuard.redact(sample)
            assertTrue("[REDACTED]" in clean)
            for (secret in listOf(mac, bssid, dotted, ssid, suffix, password, serial, "29.650991", "113.981267")) {
                assertFalse(secret in clean, "credential survived redaction")
            }
            assertFalse(Regex("(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}").containsMatchIn(clean))
        }
    }

    @Test
    fun contextSpecificBareValuesCanBeRemovedAndOnlyApprovedDeviceLabelsAreStored() {
        val opaque = "abc def ghi ajn fopq"
        assertFalse(opaque in RedactionGuard.redact("contact $opaque", knownSecrets = listOf(opaque)))
        assertTrue(RedactionGuard.model("FUJIFILM X-T30 III") == "FUJIFILM X-T30 III")
        assertTrue(RedactionGuard.model("X-T30 III serial=6DA2A81529") == null)
        assertTrue(RedactionGuard.rom("Android 15") == "Android 15")
    }
}
