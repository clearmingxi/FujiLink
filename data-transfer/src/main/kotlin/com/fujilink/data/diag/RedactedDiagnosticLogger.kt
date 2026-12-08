package com.fujilink.data.diag

import com.fujilink.core.protocol.error.ProtocolFailure
import com.fujilink.data.db.DiagnosticEvent
import com.fujilink.data.db.FujiLinkDatabase
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class DiagnosticStage {
    BLE_SCAN, BLE_CONNECT, BLE_PAIR, WIFI_WAKE, WIFI_JOIN, SESSION_OPEN, READY, RECOVERY, TRANSFER, PUBLISH,
    FOREGROUND_START_BLOCKED, FOREGROUND_PERMISSION_DENIED,
}

enum class DiagnosticKind { STARTED, SUCCEEDED, FAILED, RECOVERING }

class DiagnosticDevice(val model: String? = null, val firmware: String? = null, val rom: String? = null)

/** The event API accepts structured codes and approved labels only. */
class RedactedDiagnosticLogger(database: FujiLinkDatabase) {
    private val dao = database.diagnosticEvents()

    suspend fun record(
        sessionId: UUID,
        stage: DiagnosticStage,
        kind: DiagnosticKind,
        failure: ProtocolFailure? = null,
        durationMs: Double? = null,
        device: DiagnosticDevice? = null,
    ) {
        val details = JSONObject()
        failure?.ptpCode?.let { details.put("ptp_code", it) }
        failure?.gattStatus?.let { details.put("gatt_status", it) }
        failure?.gattOperation?.let { details.put("gatt_operation", it) }
        failure?.wifiFailureStatus?.let { details.put("wifi_failure_status", it) }
        failure?.requiredBytes?.let { details.put("required_bytes", it) }
        failure?.availableBytes?.let { details.put("available_bytes", it) }
        device?.model?.let(RedactionGuard::model)?.let { details.put("model", it) }
        device?.firmware?.let(RedactionGuard::firmware)?.let { details.put("firmware", it) }
        device?.rom?.let(RedactionGuard::rom)?.let { details.put("rom", it) }
        dao.append(
            DiagnosticEvent(
                monotonicMs = System.nanoTime() / 1_000_000L,
                wallMs = System.currentTimeMillis(),
                sessionId = sessionId.toString(),
                stage = stage,
                event = kind,
                layer = failure?.layer,
                reasonCode = failure?.reason,
                durationMs = durationMs?.takeIf { it.isFinite() && it >= 0 },
                extraJson = details.toString(),
            ),
        )
    }

    /** Writes one valid JSON object per line. The caller owns the destination stream. */
    suspend fun exportJsonl(destination: OutputStream) = withContext(Dispatchers.IO) {
        val writer = destination.bufferedWriter(Charsets.UTF_8)
        for (event in dao.snapshot()) {
            val line = JSONObject().apply {
                put("id", event.id)
                put("ts_mono_ms", event.monotonicMs)
                put("wall_ms", event.wallMs)
                put("session_id", event.sessionId)
                put("stage", event.stage.name)
                put("event", event.event.name)
                put("layer", event.layer?.name ?: JSONObject.NULL)
                put("reason_code", event.reasonCode?.name ?: JSONObject.NULL)
                put("duration_ms", event.durationMs ?: JSONObject.NULL)
                put("extra", JSONObject(event.extraJson))
            }
            writer.write(line.toString())
            writer.newLine()
        }
        writer.flush()
    }
}
