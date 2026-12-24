package com.yugahashimoto.andcode.data.room

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
    version = 2,
    exportSchema = false,
)
abstract class SodRoomDatabase : RoomDatabase() {
    abstract fun roomDao(): RoomDao

    companion object {
        const val DATABASE_NAME = "sod-rooms.db"

        /**
         * Phase 5d: resume/import columns on the outbox run. Additive only —
         * existing runs keep their state and simply have no baseline, so an
         * interrupted pre-5d turn offers follow-up/dismiss but no reply import.
         */
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN sessionId TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN runtimeId TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN baselineMessageIds TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN sendFingerprint TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN kind TEXT")
                    db.execSQL(
                        "ALTER TABLE room_runs ADD COLUMN readOnly INTEGER NOT NULL DEFAULT 0",
                    )
                }
            }
    }
}
