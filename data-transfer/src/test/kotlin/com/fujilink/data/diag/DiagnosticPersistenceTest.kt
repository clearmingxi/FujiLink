package com.fujilink.data.diag

import androidx.room.Room
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.db.FujiLinkDatabase
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiagnosticPersistenceTest {
    @Test
    fun latestThreeThousandRedactedEventsExportAsJsonLines() = runBlocking<Unit> {
        val database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), FujiLinkDatabase::class.java,
        ).build()
        try {
            val logger = RedactedDiagnosticLogger(database)
            val session = UUID.randomUUID()
            repeat(3_004) { i ->
                logger.record(
                    session,
                    DiagnosticStage.WIFI_JOIN,
                    DiagnosticKind.FAILED,
                    ProtocolFailure(FailureReason.WIFI_UNAVAILABLE, wifiFailureStatus = 2),
                    durationMs = i.toDouble(),
                    device = DiagnosticDevice(
                        model = "FUJIFILM-X-T30III-9UFA9812",
                        firmware = "serial=2C88910318",
                        rom = "Android 15; 02:29:1A:03:29:63",
                    ),
                )
            }
            val output = ByteArrayOutputStream()
            logger.exportJsonl(output)
            val jsonl = output.toString(Charsets.UTF_8.name())
            val lines = jsonl.lineSequence().filter { it.isNotEmpty() }.toList()
            assertEquals(3_000, lines.size)
            assertEquals(4.0, JSONObject(lines.first()).getDouble("duration_ms"))
            val last = JSONObject(lines.last())
            assertEquals(3_003.0, last.getDouble("duration_ms"))
            assertEquals("WIFI_UNAVAILABLE", last.getString("reason_code"))
            assertEquals(2, last.getJSONObject("extra").getInt("wifi_failure_status"))
            assertFalse(Regex("9UFA9812|2C88910318|02:29:1A:03:29:63").containsMatchIn(jsonl))
        } finally {
            database.close()
        }
    }
}
