package com.aritrashield.app.data.local

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface BlocklistDao {
    @Query("SELECT * FROM blocklists ORDER BY isCustom ASC, name ASC")
    fun observeAll(): Flow<List<BlocklistEntity>>

    @Query("SELECT COUNT(*) FROM blocklists")
    suspend fun count(): Int

    @Query("SELECT COALESCE(SUM(domainCount), 0) FROM blocklists WHERE isEnabled = 1")
    fun observeActiveDomainCount(): Flow<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: BlocklistEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entities: List<BlocklistEntity>)

    @Query("UPDATE blocklists SET isEnabled = :enabled, lastUpdated = :timestamp WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean, timestamp: Long = System.currentTimeMillis())

    @Delete
    suspend fun delete(entity: BlocklistEntity)
}
