package com.aritrashield.app.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        AppRuleEntity::class,
        DnsLogEntity::class,
        BlocklistEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AritraShieldDatabase : RoomDatabase() {
    abstract fun appRuleDao(): AppRuleDao
    abstract fun dnsLogDao(): DnsLogDao
    abstract fun blocklistDao(): BlocklistDao

    companion object {
        @Volatile
        private var INSTANCE: AritraShieldDatabase? = null

        fun getInstance(context: Context): AritraShieldDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AritraShieldDatabase::class.java,
                    "aritrashield.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
