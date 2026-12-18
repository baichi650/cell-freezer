package com.freezer.mobile.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Per-server, per-account database.
 *
 * The file name carries a hash of `host + username`, so switching server or
 * account never mixes two users' cached snapshots.
 */
@Database(
    entities = [
        FolderEntity::class,
        BoxEntity::class,
        SampleEntity::class,
        DraftEntity::class,
        PendingLogEntity::class,
        RecentBoxEntity::class,
    ],
    version = FreezerDb.VERSION,
    exportSchema = true,
)
abstract class FreezerDb : RoomDatabase() {

    abstract fun folderDao(): FolderDao

    abstract fun boxDao(): BoxDao

    abstract fun sampleDao(): SampleDao

    abstract fun draftDao(): DraftDao

    abstract fun pendingLogDao(): PendingLogDao

    abstract fun recentBoxDao(): RecentBoxDao

    companion object {
        /** v1 → v2 added `recent_boxes`; schema snapshots live in `app/schemas`. */
        const val VERSION = 2

        /**
         * v1 → v2. The cache only mirrors server state, so the migration just adds
         * the new table; nothing has to be recomputed.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `recent_boxes` (
                        `boxId` TEXT NOT NULL,
                        `openedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`boxId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        fun databaseName(host: String, username: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest((host.trim() + "\u0000" + username.trim()).toByteArray(Charsets.UTF_8))
            val suffix = digest.take(4).joinToString("") { "%02x".format(it) }
            return "freezer_$suffix.db"
        }

        fun build(context: Context, host: String, username: String): FreezerDb =
            Room.databaseBuilder(context, FreezerDb::class.java, databaseName(host, username))
                .addMigrations(MIGRATION_1_2)
                // Only a pre-release v0/v1 cache may be dropped; real data lives on
                // the server, so losing a stale snapshot is harmless.
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
