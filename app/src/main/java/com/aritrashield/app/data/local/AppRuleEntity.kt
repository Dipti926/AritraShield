package com.aritrashield.app.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "app_rules")
data class AppRuleEntity(
    @PrimaryKey
    val packageName: String,
    val uid: Int,
    val appName: String,
    val isSystemApp: Boolean = false,
    val wifiAllowed: Boolean = true,
    val mobileAllowed: Boolean = true,
    val backgroundBlocked: Boolean = false,
    val firewallMode: String = "ALLOW",
    val updatedAt: Long = System.currentTimeMillis()
)
