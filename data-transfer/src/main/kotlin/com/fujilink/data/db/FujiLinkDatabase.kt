package com.fujilink.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [CameraProfile::class, TransferJob::class, ImportedMedia::class, DiagnosticEvent::class],
    version = 1,
    exportSchema = true,
)
abstract class FujiLinkDatabase : RoomDatabase() {
    abstract fun cameraProfiles(): CameraProfileDao
    internal abstract fun transferJobs(): TransferJobDao
    internal abstract fun importHistory(): ImportHistoryDao
    internal abstract fun diagnosticEvents(): DiagnosticDao

    companion object {
        fun open(context: Context): FujiLinkDatabase =
            Room.databaseBuilder(context.applicationContext, FujiLinkDatabase::class.java, "fujilink.db").build()
    }
}
