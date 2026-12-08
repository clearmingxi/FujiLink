package com.fujilink.app.integration

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.Settings
import com.fujilink.feature.ui.UiErrorAction
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.json.JSONException
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SystemIntentsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test
    fun systemActionsOpenTheirSettingsScreens() {
        val expected = mapOf(UiErrorAction.ENABLE_BLUETOOTH to Settings.ACTION_BLUETOOTH_SETTINGS,
            UiErrorAction.ENABLE_WIFI to Settings.ACTION_WIFI_SETTINGS, UiErrorAction.MANUAL_WIFI to Settings.ACTION_WIFI_SETTINGS,
            UiErrorAction.MANAGE_STORAGE to Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
        for ((action, systemAction) in expected) assertEquals(systemAction, SystemIntents.settings(action).action)
        val appSettings = SystemIntents.appSettings(app.packageName)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, appSettings.action)
        assertEquals(Uri.parse("package:${app.packageName}"), appSettings.data)
    }

    @Test
    fun publishedMediaUsesTheProviderMimeTypeAndReadOnlyGrants() {
        val uri = Uri.parse("content://media/external/images/media/1")
        val mime = "image/x-fuji-raf"
        ShadowContentResolver.registerProviderInternal("media", object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = mime
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        })
        val view = SystemIntents.viewMedia(app.contentResolver, uri)
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals(mime, view.type)
        assertEquals(uri, view.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, view.flags)

        val share = SystemIntents.shareMedia(app.contentResolver, uri)
        assertStream(share, uri, mime)
        assertFailsWith<IllegalArgumentException> {
            SystemIntents.shareMedia(app.contentResolver, Uri.parse("file:///private/file.jpg"))
        }
    }

    @Test
    fun diagnosticShareWritesOnlyApprovedFieldsAndPrunesOldExports() {
        app.contentResolver.getType(Uri.parse("content://${app.packageName}.diagnostics/diagnostics/sample.jsonl"))
        val clock = Clock.fixed(Instant.parse("2026-12-08T00:00:00Z"), ZoneOffset.UTC)
        val directory = File(app.cacheDir, "diagnostics").apply { mkdirs() }
        val old = File(directory, "fujilink-diagnostics-1.jsonl").apply { writeText("old") }
        assertTrue(old.setLastModified(1_000L))
        val unrelated = File(directory, "other.jsonl").apply { writeText("untouched") }
        assertTrue(unrelated.setLastModified(1_000L))
        val session = "45f7a866-7ef0-430f-bc9e-8b96b544ac2b"
        val jsonl = """{"id":1,"wall_ms":5,"session_id":"$session","stage":"WIFI_JOIN","event":"FAILED","layer":"WIFI","reason_code":"WIFI_UNAVAILABLE","duration_ms":1.5,"extra":{"model":"X-T30 III","rom":"Android 15","firmware":"1.10","wifi_failure_status":3,"ssid":"FUJIFILM_private-ap","mac":"AA:BB:CC:DD:EE:FF","password":"AbCdEfGhIjKlMnOpQrSt","serial":"MASKME1234","gps":"22.54321, 113.98765"}}""" + "\n" +
            """{"session_id":"AA:BB:CC:DD:EE:FF","stage":"private-stage","extra":{"model":"FUJIFILM_private-ap","rom":"GPS=22.54321, 113.98765","firmware":"MASKME1234"}}"""

        val exporter = DiagnosticsExport(app, clock)
        val uri = exporter.write(jsonl)
        assertEquals("/diagnostics/fujilink-diagnostics-${clock.millis()}.jsonl", uri.path)
        assertFalse(old.exists())
        assertTrue(unrelated.exists())
        val text = assertNotNull(app.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
        val lines = text.trimEnd().lines().map(::JSONObject)
        assertEquals(2, lines.size)
        assertEquals(session, lines[0].getString("session_id"))
        assertEquals("WIFI_UNAVAILABLE", lines[0].getString("reason_code"))
        assertEquals(3, lines[0].getJSONObject("extra").getInt("wifi_failure_status"))
        assertEquals("X-T30 III", lines[0].getJSONObject("extra").getString("model"))
        assertEquals(0, lines[1].getJSONObject("extra").length())
        listOf("private-stage", "AA:BB:CC:DD:EE:FF", "private-ap", "AbCdEfGhIjKlMnOpQrSt", "MASKME1234",
            "22.54321", "113.98765").forEach { assertFalse(it in text) }
        assertStream(SystemIntents.shareDiagnostics(uri), uri, "application/x-ndjson")

        assertNotEquals(uri, exporter.write(jsonl))
        val count = assertNotNull(directory.list()).size
        assertFailsWith<JSONException> { exporter.write("malformed") }
        assertEquals(count, assertNotNull(directory.list()).size)
    }

    private fun assertStream(intent: Intent, uri: Uri, type: String) {
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals(type, intent.type)
        assertEquals(uri, intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags)
    }
}
