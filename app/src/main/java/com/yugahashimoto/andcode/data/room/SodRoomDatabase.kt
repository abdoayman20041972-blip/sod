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
        RoomAuditEventEntity::class,
    ],
    version = 5,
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

        /**
         * Phase 5f: the append-only audit trail. Additive only - a new table,
         * existing rooms/members/messages/runs/approvals are untouched, and
         * the trail simply starts empty for rooms created before 5f.
         */
        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `room_audit_events` (" +
                            "`id` TEXT NOT NULL, `roomId` TEXT NOT NULL, `type` TEXT NOT NULL, " +
                            "`actorKind` TEXT NOT NULL, `memberId` TEXT, `memberSlug` TEXT, " +
                            "`toolId` TEXT, `decision` TEXT, `riskClass` TEXT, " +
                            "`redactionCount` INTEGER NOT NULL, `redactionKinds` TEXT NOT NULL, " +
                            "`detail` TEXT NOT NULL, `createdAtMillis` INTEGER NOT NULL, " +
                            "PRIMARY KEY(`id`))",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_room_audit_events_roomId_createdAtMillis` " +
                            "ON `room_audit_events` (`roomId`, `createdAtMillis`)",
                    )
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `index_room_audit_events_roomId_type` " +
                            "ON `room_audit_events` (`roomId`, `type`)",
                    )
                }
            }

        /**
         * Phase 10: member identity (account profile + tool) recorded on
         * session bindings and runs, plus the session identity fingerprint.
         * Additive only. Existing bindings keep null identity, which the
         * gateway treats as unproven: it opens a fresh session under the
         * member's own account instead of resuming a session whose account
         * is unknown. No room, member, message, or run is rewritten.
         */
        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE member_sessions ADD COLUMN accountProfileId TEXT")
                    db.execSQL("ALTER TABLE member_sessions ADD COLUMN toolId TEXT")
                    db.execSQL("ALTER TABLE member_sessions ADD COLUMN identityFingerprint TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN accountProfileId TEXT")
                    db.execSQL("ALTER TABLE room_runs ADD COLUMN toolId TEXT")
                }
            }

        /**
         * Coordinator limits become owner settings (owner order 2026-12-27):
         * no settings UI ever existed, so a stored exactly-3/6 is the old
         * built-in default, never an owner choice. Only those rooms reset
         * to 0 = unlimited; any other stored values are left untouched,
         * as docs/COORDINATOR_ROLES.md specifies. The owner can set a
         * limit per room afterwards. No schema change beyond the version
         * bump.
         */
        val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "UPDATE rooms SET maxHops = 0, maxTurnsPerUserMessage = 0 " +
                            "WHERE maxHops = 3 AND maxTurnsPerUserMessage = 6",
                    )
                }
            }
    }
}
