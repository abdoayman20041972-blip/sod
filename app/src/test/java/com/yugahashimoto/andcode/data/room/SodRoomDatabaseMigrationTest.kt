package com.yugahashimoto.andcode.data.room

import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Coordinator limits (owner order 2026-12-27): a new room is unlimited
 * (0/0), and migration 4->5 resets only a stored exactly-3/6 to 0/0,
 * because no settings UI ever existed and that pair was only the old
 * default; any other stored values stay untouched.
 */
class SodRoomDatabaseMigrationTest {
    @Test
    fun newRoomDefaultsToUnlimitedLimits() {
        val room =
            RoomEntity(
                id = "room-1",
                title = "Room",
                workspacePath = "/tmp",
                state = "idle",
                createdAtMillis = 1L,
                updatedAtMillis = 1L,
            )
        assertEquals(0, room.maxHops)
        assertEquals(0, room.maxTurnsPerUserMessage)
    }

    @Test
    fun migration4To5ResetsOnlyStoredThreeSixToUnlimited() {
        assertEquals(4, SodRoomDatabase.MIGRATION_4_5.startVersion)
        assertEquals(5, SodRoomDatabase.MIGRATION_4_5.endVersion)

        val statements = mutableListOf<String>()
        val db =
            Proxy.newProxyInstance(
                SupportSQLiteDatabase::class.java.classLoader,
                arrayOf(SupportSQLiteDatabase::class.java),
            ) { _, method, args ->
                if (method.name == "execSQL") {
                    statements += args?.firstOrNull() as String
                }
                when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    else -> null
                }
            } as SupportSQLiteDatabase

        SodRoomDatabase.MIGRATION_4_5.migrate(db)

        assertEquals(
            listOf(
                "UPDATE rooms SET maxHops = 0, maxTurnsPerUserMessage = 0 " +
                    "WHERE maxHops = 3 AND maxTurnsPerUserMessage = 6",
            ),
            statements,
        )
    }
}
