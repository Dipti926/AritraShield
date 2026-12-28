package com.aritrashield.app.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AppRuleDao {
    @Query("SELECT * FROM app_rules ORDER BY appName COLLATE NOCASE ASC")
    fun observeAllRules(): Flow<List<AppRuleEntity>>

    @Query("SELECT * FROM app_rules")
    suspend fun getAllRules(): List<AppRuleEntity>

    @Query("SELECT * FROM app_rules WHERE packageName = :packageName LIMIT 1")
    suspend fun getRule(packageName: String): AppRuleEntity?

    @Query("SELECT COUNT(*) FROM app_rules WHERE firewallMode != 'ALLOW' OR wifiAllowed = 0 OR mobileAllowed = 0")
    fun observeBlockedRuleCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRule(rule: AppRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRules(rules: List<AppRuleEntity>)

    @Query("UPDATE app_rules SET wifiAllowed = :allowed, updatedAt = :timestamp WHERE packageName = :packageName")
    suspend fun updateWifiAllowed(packageName: String, allowed: Boolean, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE app_rules SET mobileAllowed = :allowed, updatedAt = :timestamp WHERE packageName = :packageName")
    suspend fun updateMobileAllowed(packageName: String, allowed: Boolean, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE app_rules SET backgroundBlocked = :blocked, firewallMode = CASE WHEN :blocked = 1 THEN 'SOFT_ALLOW' ELSE 'ALLOW' END, updatedAt = :timestamp WHERE isSystemApp = 0")
    suspend fun blockAllUserBackground(blocked: Boolean, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE app_rules SET wifiAllowed = 1, mobileAllowed = 1, backgroundBlocked = 0, firewallMode = 'ALLOW', updatedAt = :timestamp")
    suspend fun resetAllRules(timestamp: Long = System.currentTimeMillis())

    @Query("DELETE FROM app_rules")
    suspend fun clearAll()
}
