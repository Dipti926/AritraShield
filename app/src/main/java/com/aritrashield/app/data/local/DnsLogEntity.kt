package com.aritrashield.app.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "dns_logs")
data class DnsLogEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val domain: String,
    val packageName: String,
    val appName: String,
    val queryType: String = "A",
    val isBlocked: Boolean,
    val matchedList: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)
