package com.fujilink.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import com.fujilink.core.protocol.error.FailureLayer
import com.fujilink.core.protocol.error.FailureReason
import com.fujilink.data.diag.DiagnosticKind
import com.fujilink.data.diag.DiagnosticStage

@Entity(tableName = "diagnostic_events")
internal data class DiagnosticEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "ts_mono_ms") val monotonicMs: Long,
    @ColumnInfo(name = "wall_ms") val wallMs: Long,
    @ColumnInfo(name = "session_id") val sessionId: String,
    val stage: DiagnosticStage,
    val event: DiagnosticKind,
    val layer: FailureLayer?,
    @ColumnInfo(name = "reason_code") val reasonCode: FailureReason?,
    @ColumnInfo(name = "duration_ms") val durationMs: Double?,
    @ColumnInfo(name = "extra_json") val extraJson: String,
)

@Dao
internal abstract class DiagnosticDao {
    @Insert
    protected abstract suspend fun insert(event: DiagnosticEvent)

    @Query("DELETE FROM diagnostic_events WHERE id <= (SELECT id FROM diagnostic_events ORDER BY id DESC LIMIT 1 OFFSET 3000)")
    protected abstract suspend fun prune()

    @Transaction
    open suspend fun append(event: DiagnosticEvent) {
        insert(event)
        prune()
    }

    @Query("SELECT * FROM diagnostic_events ORDER BY id")
    abstract suspend fun snapshot(): List<DiagnosticEvent>
}
