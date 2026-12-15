package com.aifinancial.mobile.data.local

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Stage 3's schema bump: adds the three read-cache tables and deliberately
 * never touches `pending_documents`, whose rows may be the only record of a
 * document the user captured offline and hasn't uploaded yet.
 *
 * The SQL is copied verbatim from Room's own exported schema
 * (`app/schemas/.../2.json`), not hand-derived from the entities: Room
 * compares the migrated tables against that schema when it opens the
 * database, and throws on any difference.
 */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `cached_transactions` (`id` TEXT NOT NULL, " +
                "`documentId` TEXT NOT NULL, `date` TEXT NOT NULL, `description` TEXT NOT NULL, " +
                "`amount` REAL NOT NULL, `currency` TEXT NOT NULL, `type` TEXT NOT NULL, " +
                "`category` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `cached_budgets` (`id` TEXT NOT NULL, " +
                "`category` TEXT NOT NULL, `monthlyLimit` REAL NOT NULL, `amountSpent` REAL NOT NULL, " +
                "`percentUtilized` REAL NOT NULL, `isExceeded` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `cache_metadata` (`cacheKey` TEXT NOT NULL, " +
                "`lastUpdatedEpochMillis` INTEGER NOT NULL, PRIMARY KEY(`cacheKey`))",
        )
    }
}
