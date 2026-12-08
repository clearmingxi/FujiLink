package com.fujilink.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Local credentials. Keep the generated string representation free of field values. */
@Entity(tableName = "camera_profiles")
class CameraProfile(
    @PrimaryKey @ColumnInfo(name = "camera_key") val cameraKey: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "model_name") val modelName: String? = null,
    @ColumnInfo(name = "firmware_version") val firmwareVersion: String? = null,
    @ColumnInfo(name = "ble_address") val bleAddress: String? = null,
    @ColumnInfo(name = "basic_token_b64") val basicTokenBase64: String? = null,
    @ColumnInfo(name = "secure_ble") val secureBle: Boolean = false,
    @ColumnInfo(name = "last_connected_at") val lastConnectedAt: Long = 0,
)

@Dao
interface CameraProfileDao {
    @Query("SELECT * FROM camera_profiles ORDER BY last_connected_at DESC")
    fun observe(): Flow<List<CameraProfile>>

    @Query("SELECT * FROM camera_profiles WHERE camera_key = :key")
    suspend fun find(key: String): CameraProfile?

    @Upsert
    suspend fun save(profile: CameraProfile)

    @Query("DELETE FROM camera_profiles WHERE camera_key = :cameraKey")
    suspend fun delete(cameraKey: String)
}
