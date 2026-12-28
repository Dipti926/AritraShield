package com.aritrashield.app.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "blocklists")
data class BlocklistEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val name: String,
    val url: String,
    val description: String,
    val domainCount: Long = 0,
    val isEnabled: Boolean = true,
    val isCustom: Boolean = false,
    val lastUpdated: Long = System.currentTimeMillis()
)
