package com.aritrashield.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DnsLogDao {
    @Query("SELECT * FROM dns_logs ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentLogs(limit: Int = 100): Flow<List<DnsLogEntity>>

    @Query("SELECT COUNT(*) FROM dns_logs WHERE isBlocked = 1")
    fun observeBlockedCount(): Flow<Long>

    @Query("SELECT COUNT(*) FROM dns_logs WHERE isBlocked = 0")
    fun observeAllowedCount(): Flow<Long>

    @Query("SELECT COUNT(*) FROM dns_logs WHERE isBlocked = 1 AND timestamp >= :sinceMs")
    fun observeBlockedSince(sinceMs: Long): Flow<Long>

    @Query("SELECT COUNT(*) FROM dns_logs WHERE isBlocked = 0 AND timestamp >= :sinceMs")
    fun observeAllowedSince(sinceMs: Long): Flow<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: DnsLogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLogs(logs: List<DnsLogEntity>)

    @Query("UPDATE dns_logs SET isBlocked = :blocked, matchedList = :reason WHERE domain = :domain")
    suspend fun updateDomainStatus(domain: String, blocked: Boolean, reason: String?)

    @Query("DELETE FROM dns_logs")
    suspend fun clearLogs()

    @Query("DELETE FROM dns_logs WHERE id NOT IN (SELECT id FROM dns_logs ORDER BY timestamp DESC LIMIT :maxRows)")
    suspend fun trimOldLogs(maxRows: Int = 2000)
}
