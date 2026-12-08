package com.fujilink.app.integration

import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.fujilink.feature.ui.UiErrorAction

internal object SystemIntents {
    fun settings(action: UiErrorAction): Intent = Intent(when (action) {
        UiErrorAction.ENABLE_BLUETOOTH -> Settings.ACTION_BLUETOOTH_SETTINGS
        UiErrorAction.ENABLE_WIFI, UiErrorAction.MANUAL_WIFI -> Settings.ACTION_WIFI_SETTINGS
        UiErrorAction.MANAGE_STORAGE -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
        else -> error("Expected an Android settings action")
    })

    fun appSettings(packageName: String): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

    fun viewMedia(resolver: ContentResolver, uri: Uri): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri.requireContent(), contentType(resolver, uri))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun shareMedia(resolver: ContentResolver, uri: Uri): Intent =
        share(uri.requireContent(), contentType(resolver, uri))

    fun shareDiagnostics(uri: Uri): Intent = share(uri.requireContent(), "application/x-ndjson")

    private fun share(uri: Uri, mimeType: String): Intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(null, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun contentType(resolver: ContentResolver, uri: Uri): String =
        resolver.getType(uri) ?: "application/octet-stream"

    private fun Uri.requireContent(): Uri {
        require(scheme == ContentResolver.SCHEME_CONTENT && !authority.isNullOrBlank())
        return this
    }
}
