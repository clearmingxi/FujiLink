package com.fujilink.feature.gallery

import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.core.protocol.ptp.MediaKind
import com.fujilink.core.protocol.ptp.PtpObjectInfo
import com.fujilink.data.coordinator.ConnectionState
import com.fujilink.data.coordinator.TransportMode
import com.fujilink.data.db.ImportedMedia
import com.fujilink.feature.ui.UiError
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

enum class GalleryFilter(val label: String, private val kind: MediaKind? = null) {
    ALL("全部"), UNIMPORTED("未导入"), JPG("JPG", MediaKind.JPG), RAW("RAW", MediaKind.RAF), VIDEO("视频", MediaKind.MOV);

    internal fun includes(item: GalleryMedia): Boolean = when (this) {
        ALL -> true
        UNIMPORTED -> !item.imported
        else -> item.info.kind == kind
    }

    internal fun availableIn(mode: TransportMode): Boolean =
        mode == TransportMode.USB || this != RAW && this != VIDEO
}

data class GalleryMedia(val info: PtpObjectInfo, val imported: Boolean, val downloading: Boolean)

data class GalleryCell(
    val handle: UInt,
    val media: List<GalleryMedia> = emptyList(),
    val failed: Boolean = false,
) {
    val handles: List<UInt> get() = media.map { it.info.handle }.ifEmpty { listOf(handle) }
    val badge: String? get() = if (media.size == 2) "R+J" else media.firstOrNull()?.info?.kind?.name
    val imported: Boolean get() = media.isNotEmpty() && media.all { it.imported }
    val downloading: Boolean get() = media.any { it.downloading }
}

data class GalleryDay(val date: LocalDate?, val awaitingMetadata: Boolean, val cells: List<GalleryCell>) {
    val label: String get() = when {
        awaitingMetadata -> "待读取"
        date == null -> "未知拍摄日期"
        else -> date.toString()
    }
}

data class GalleryUiState(
    val session: ConnectionState.Ready? = null,
    val filter: GalleryFilter = GalleryFilter.ALL,
    val days: List<GalleryDay> = emptyList(),
    val selected: List<UInt> = emptyList(),
    val knownSelectedBytes: Long = 0,
    val hasUnknownSelectedSize: Boolean = false,
    val refreshing: Boolean = false,
    val submitting: Boolean = false,
    val message: String? = null,
    val error: UiError? = null,
)

/** Browse-mode Wi-Fi sizes can describe a resized image. These matches are UI hints. */
internal class ImportHistoryIndex(rows: List<ImportedMedia>) {
    private val byIdentity = rows.groupBy { ImportKey(it.cameraKey, it.storageId, it.fileName, it.captureTime) }

    fun matches(session: ConnectionState.Ready, info: PtpObjectInfo): List<ImportedMedia> =
        byIdentity[ImportKey(session.cameraKey, info.storageId.toLong(), info.filename, info.captureDate)].orEmpty()
            .let { matches -> if (session.mode == TransportMode.USB) matches.filter { it.fileSize == info.size } else matches }

    private data class ImportKey(val cameraKey: String, val storageId: Long, val fileName: String, val captureTime: String)
}

internal fun PtpObjectInfo.isGalleryMedia(mode: TransportMode): Boolean =
    !isFolder && kind != null && (mode == TransportMode.USB || kind == MediaKind.JPG)

internal fun FailureReason.isMissingVideoThumbnail(kind: MediaKind?): Boolean =
    kind == MediaKind.MOV && this in MISSING_VIDEO_THUMBNAIL_REASONS

private val MISSING_VIDEO_THUMBNAIL_REASONS = setOf(
    FailureReason.PTP_REFUSED,
    FailureReason.BAD_MEDIA,
    FailureReason.UNSUPPORTED_MEDIA,
)

internal fun galleryDays(
    handles: List<UInt>,
    described: Map<UInt, PtpObjectInfo>,
    failed: Set<UInt>,
    session: ConnectionState.Ready,
    filter: GalleryFilter,
    imported: ImportHistoryIndex,
    downloading: (PtpObjectInfo) -> Boolean,
): List<GalleryDay> {
    val known = handles.mapNotNull { handle ->
        described[handle]?.takeIf { it.isGalleryMedia(session.mode) }?.let { info ->
            GalleryMedia(info, imported.matches(session, info).isNotEmpty(), downloading(info))
        }
    }.filter(filter::includes)
    val pairs = if (session.mode == TransportMode.USB) rawJpegPairs(known) else emptyMap()
    val seen = mutableSetOf<UInt>()
    val groups = known.mapNotNull { item ->
        val handle = item.info.handle
        if (!seen.add(handle)) return@mapNotNull null
        val group = pairs[handle] ?: listOf(item)
        seen.addAll(group.map { it.info.handle })
        GalleryCell(group.first().info.handle, group)
    }.groupBy { cell -> cell.media.first().info.captureDay() }

    return buildList {
        for (date in groups.keys.filterNotNull().sortedDescending()) add(GalleryDay(date, false, groups.getValue(date)))
        groups[null]?.let { add(GalleryDay(null, false, it)) }
        val unknown = handles.filterNot(described::containsKey).map { GalleryCell(it, failed = it in failed) }
        if (unknown.isNotEmpty()) add(GalleryDay(null, true, unknown))
    }
}

private fun rawJpegPairs(known: List<GalleryMedia>): Map<UInt, List<GalleryMedia>> = buildMap {
    val candidates = known.filter { it.info.kind == MediaKind.JPG || it.info.kind == MediaKind.RAF }
        .groupBy { (info) -> PairKey(info.storageId, info.parentObject, info.filename.substringBeforeLast('.').uppercase(Locale.ROOT)) }
    for (group in candidates.values) {
        val jpeg = group.singleOrNull { it.info.kind == MediaKind.JPG } ?: continue
        val raw = group.singleOrNull { it.info.kind == MediaKind.RAF } ?: continue
        val pair = listOf(jpeg, raw)
        for (item in pair) put(item.info.handle, pair)
    }
}

private data class PairKey(val storageId: UInt, val parent: UInt, val stem: String)

private fun PtpObjectInfo.captureDay(): LocalDate? = try {
    LocalDate.parse(captureDate.take(8), DateTimeFormatter.BASIC_ISO_DATE)
} catch (_: DateTimeParseException) {
    null
}
