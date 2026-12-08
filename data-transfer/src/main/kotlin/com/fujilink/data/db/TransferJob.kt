package com.fujilink.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.data.coordinator.TransportMode
import kotlinx.coroutines.flow.Flow

enum class JobStatus { QUEUED, PREPARING, DOWNLOADING, VERIFYING, COMPLETED, PAUSED, FAILED, CANCELLED }

@Entity(
    tableName = "transfer_jobs",
    indices = [Index("batch_id"), Index("dedup_fingerprint"), Index(value = ["camera_key", "transport_mode", "status"])],
)
data class TransferJob(
    @PrimaryKey @ColumnInfo(name = "job_id") val jobId: String,
    @ColumnInfo(name = "batch_id") val batchId: String,
    @ColumnInfo(name = "camera_key") val cameraKey: String,
    @ColumnInfo(name = "transport_mode") val transportMode: TransportMode,
    @ColumnInfo(name = "session_handle") val sessionHandle: Long,
    @ColumnInfo(name = "storage_id") val storageId: Long,
    @ColumnInfo(name = "file_name") val fileName: String,
    @ColumnInfo(name = "format_code") val formatCode: Int,
    @ColumnInfo(name = "expected_size") val expectedSize: Long,
    @ColumnInfo(name = "capture_time") val captureTime: String,
    @ColumnInfo(name = "capture_time_or_prefix_hash") val captureTimeOrPrefixHash: String,
    @ColumnInfo(name = "dedup_fingerprint") val dedupFingerprint: String,
    val status: JobStatus = JobStatus.QUEUED,
    @ColumnInfo(name = "bytes_transferred") val bytesTransferred: Long = 0,
    @ColumnInfo(name = "part_file_path") val partFilePath: String,
    @ColumnInfo(name = "pending_uri") val pendingUri: String? = null,
    @ColumnInfo(name = "published_uri") val publishedUri: String? = null,
    @ColumnInfo(name = "error_layer") val errorLayer: FailureLayer? = null,
    @ColumnInfo(name = "error_code") val errorCode: FailureReason? = null,
    @ColumnInfo(name = "error_detail") val errorDetail: String? = null,
    @ColumnInfo(name = "retry_count") val retryCount: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = createdAt,
)

@Dao
internal interface TransferJobDao {
    @Query("SELECT * FROM transfer_jobs ORDER BY updated_at DESC, created_at DESC, rowid DESC")
    fun observe(): Flow<List<TransferJob>>

    @Query("SELECT * FROM transfer_jobs WHERE job_id = :id")
    suspend fun find(id: String): TransferJob?

    @Query(
        """SELECT * FROM transfer_jobs WHERE camera_key = :key AND transport_mode = :mode
           AND status = 'QUEUED' ORDER BY created_at, rowid""",
    )
    suspend fun queued(key: String, mode: TransportMode): List<TransferJob>

    @Query(
        """SELECT EXISTS(SELECT 1 FROM transfer_jobs
           WHERE dedup_fingerprint = :fingerprint AND status NOT IN ('CANCELLED', 'COMPLETED'))""",
    )
    suspend fun isOutstanding(fingerprint: String): Boolean

    @Query("SELECT * FROM transfer_jobs WHERE status IN ('COMPLETED', 'CANCELLED')")
    suspend fun terminal(): List<TransferJob>

    @Query("SELECT * FROM transfer_jobs WHERE status = 'COMPLETED'")
    suspend fun completed(): List<TransferJob>

    @Query("SELECT * FROM transfer_jobs WHERE batch_id = :batchId")
    suspend fun forBatch(batchId: String): List<TransferJob>

    @Query("DELETE FROM transfer_jobs WHERE job_id = :jobId")
    suspend fun delete(jobId: String)

    @Query("DELETE FROM transfer_jobs WHERE status = 'COMPLETED' AND dedup_fingerprint = :fingerprint")
    suspend fun deleteCompleted(fingerprint: String)

    @Query(
        """UPDATE transfer_jobs SET status = 'QUEUED', error_layer = 'STORAGE_MEDIA',
           error_code = 'PROCESS_INTERRUPTED', error_detail = NULL, updated_at = :now
           WHERE status IN ('PREPARING', 'DOWNLOADING', 'VERIFYING')""",
    )
    suspend fun recoverInterrupted(now: Long)

    @Insert
    suspend fun insert(job: TransferJob)

    @Update
    suspend fun update(job: TransferJob)
}
