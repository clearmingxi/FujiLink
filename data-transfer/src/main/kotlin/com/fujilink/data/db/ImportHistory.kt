package com.fujilink.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "import_history",
    primaryKeys = ["camera_key", "storage_id", "file_name", "file_size", "capture_time_or_prefix_hash"],
    indices = [Index(value = ["dedup_fingerprint"], unique = true)],
)
data class ImportedMedia(
    @ColumnInfo(name = "camera_key") val cameraKey: String,
    @ColumnInfo(name = "storage_id") val storageId: Long,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    @ColumnInfo(name = "capture_time") val captureTime: String,
    @ColumnInfo(name = "capture_time_or_prefix_hash") val captureTimeOrPrefixHash: String,
    @ColumnInfo(name = "dedup_fingerprint") val dedupFingerprint: String,
    @ColumnInfo(name = "content_sha256") val contentSha256: String,
    @ColumnInfo(name = "published_uri") val publishedUri: String,
    @ColumnInfo(name = "published_at") val publishedAt: Long,
)

@Dao
internal interface ImportHistoryDao {
    @Query("SELECT * FROM import_history WHERE camera_key = :cameraKey ORDER BY published_at DESC")
    fun observeImportedMedia(cameraKey: String): Flow<List<ImportedMedia>>

    @Query("SELECT * FROM import_history")
    suspend fun all(): List<ImportedMedia>

    @Query("SELECT * FROM import_history WHERE dedup_fingerprint = :fingerprint")
    suspend fun find(fingerprint: String): ImportedMedia?

    @Query("DELETE FROM import_history WHERE dedup_fingerprint = :fingerprint")
    suspend fun delete(fingerprint: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun record(media: ImportedMedia)
}
