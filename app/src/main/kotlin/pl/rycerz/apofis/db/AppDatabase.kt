package pl.rycerz.apofis.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Cache of the server transcript plus the user's unsent messages. */
@Database(
    entities = [SessionEntity::class, MessageEntity::class, PendingSendEntity::class, ActiveRunEntity::class, ReplyOutcomeEntity::class, NoticeOutboxEntity::class, NoticeStateEntity::class, ImageBindingEntity::class, AgentFileEntity::class],
    version = 8,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun pendingSendDao(): PendingSendDao
    abstract fun activeRunDao(): ActiveRunDao
    abstract fun replyOutcomeDao(): ReplyOutcomeDao
    abstract fun noticeOutboxDao(): NoticeOutboxDao
    abstract fun noticeStateDao(): NoticeStateDao
    abstract fun imageBindingDao(): ImageBindingDao
    abstract fun agentFileDao(): AgentFileDao
}

/** Version 6 adds the record of archived chats of other sources; nothing else changes. */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ArchivedOtherEntity` (`root` TEXT NOT NULL, `id` TEXT NOT NULL, `source` TEXT NOT NULL, `label` TEXT NOT NULL, " +
                "`startedAt` REAL NOT NULL, `lastActive` REAL, PRIMARY KEY(`root`))",
        )
    }
}

/** Version 7 adds the time up to which a chat was told; null, so the next list is the baseline and nothing old is told. */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `SessionEntity` ADD COLUMN `toldAt` REAL")
    }
}

/** Version 8 stores chats of other sources like all others, marked read only; those archived on this phone move over. */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `SessionEntity` ADD COLUMN `readOnly` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "INSERT OR IGNORE INTO SessionEntity (`key`, currentId, lineageIds, title, pinned, archived, startedAt, lastActiveAt, messageCount, stale, existsOnServer, hidden, readOnly) " +
                "SELECT root, id, '', label, 0, 1, startedAt, lastActive, 1, 1, 1, 0, 1 FROM ArchivedOtherEntity",
        )
        db.execSQL("DROP TABLE ArchivedOtherEntity")
    }
}

/** Every migration, oldest first; version 5 is the oldest one this app id was released with. */
val ALL_MIGRATIONS = arrayOf(MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)

/** The app's database as users get it; no destructive fallback, so a missing migration fails instead of wiping data. */
fun openAppDatabase(context: Context, name: String = "apofis.db", migrations: Array<Migration> = ALL_MIGRATIONS): AppDatabase =
    Room.databaseBuilder(context, AppDatabase::class.java, name).addMigrations(*migrations).build()
