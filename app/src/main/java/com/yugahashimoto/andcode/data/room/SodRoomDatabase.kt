package com.yugahashimoto.andcode.data.room

import androidx.room.Database
import androidx.room.RoomDatabase

/**
 * Separate database for group rooms (`sod-rooms.db`), so room schema evolution
 * never touches agent session storage.
 */
@Database(
    entities = [
        RoomEntity::class,
        AccountProfileEntity::class,
        MemberEntity::class,
        MemberSessionEntity::class,
        RoomMessageEntity::class,
        TaskEntity::class,
        RunEntity::class,
        ApprovalRecordEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class SodRoomDatabase : RoomDatabase() {
    abstract fun roomDao(): RoomDao

    companion object {
        const val DATABASE_NAME = "sod-rooms.db"
    }
}
