package com.fujilink.app.integration

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.data.diag.DiagnosticKind
import com.fujilink.data.diag.DiagnosticStage
import com.fujilink.data.diag.RedactionGuard
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import org.json.JSONObject

class DiagnosticFileProvider : FileProvider()

internal class DiagnosticsExport(private val context: Context, private val clock: Clock = Clock.systemUTC()) {
    @Synchronized
    fun write(jsonl: String): Uri {
        val directory = File(context.cacheDir, "diagnostics")
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Diagnostics cache unavailable")
        val now = clock.millis()
        val cutoff = now - Duration.ofDays(1).toMillis()
        directory.listFiles()?.filter { fileName.matches(it.name) && it.lastModified() < cutoff }?.forEach { it.delete() }

        var timestamp = now
        var file: File
        do {
            file = File(directory, "fujilink-diagnostics-${timestamp++}.jsonl")
        } while (!file.createNewFile())
        try {
            file.bufferedWriter(Charsets.UTF_8).use { writer ->
                jsonl.lineSequence().filter(String::isNotBlank).forEach { line ->
                    writer.write(redactedLine(JSONObject(line)).toString())
                    writer.newLine()
                }
            }
            return FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    // Treat the preview as a snapshot and pass only the logger's typed fields through to disk.
    private fun redactedLine(source: JSONObject): JSONObject = JSONObject().apply {
        source.copyNumbersTo(this, "id", "ts_mono_ms", "wall_ms", "duration_ms")
        put("session_id", source.optString("session_id").takeIf(sessionId::matches) ?: JSONObject.NULL)
        put("stage", source.approvedName<DiagnosticStage>("stage"))
        put("event", source.approvedName<DiagnosticKind>("event"))
        put("layer", source.approvedName<FailureLayer>("layer"))
        put("reason_code", source.approvedName<FailureReason>("reason_code"))
        put("extra", JSONObject().apply {
            source.optJSONObject("extra")?.let { extra ->
                extra.copyNumbersTo(this, "ptp_code", "gatt_status", "gatt_operation", "wifi_failure_status",
                    "required_bytes", "available_bytes")
                RedactionGuard.model(extra.optString("model"))?.let { put("model", it) }
                RedactionGuard.firmware(extra.optString("firmware"))?.let { put("firmware", it) }
                RedactionGuard.rom(extra.optString("rom"))?.let { put("rom", it) }
            }
        })
    }

    private fun JSONObject.copyNumbersTo(out: JSONObject, vararg fields: String) {
        for (field in fields) {
            val value = opt(field)
            if (value is Number || value === JSONObject.NULL) out.put(field, value)
        }
    }

    private inline fun <reified T : Enum<T>> JSONObject.approvedName(field: String): Any =
        enumValues<T>().firstOrNull { it.name == optString(field) }?.name ?: JSONObject.NULL

    private companion object {
        val sessionId = Regex("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")
        val fileName = Regex("fujilink-diagnostics-[0-9]+\\.jsonl")
    }
}
