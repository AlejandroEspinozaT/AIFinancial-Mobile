package com.aifinancial.mobile.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

// Bumping `version` always means writing a Migration in Migrations.kt and
// registering it in DatabaseModule, in the same change. This database is not
// a disposable cache: `pending_documents` is the only record of documents
// captured but not yet uploaded, and the backend has no copy to restore them
// from. "The app hasn't shipped" is not an exception — an in-place upgrade of
// a dev install silently wiped a real queue (found by device testing).
//
// exportSchema = true writes each version's schema to app/schemas/, which is
// committed so AppDatabaseMigrationTest can build the old version and prove
// the migration against it. Never edit or regenerate a past version's file.
@Database(
    entities = [
        PendingDocumentEntity::class,
        CachedTransactionEntity::class,
        CachedBudgetEntity::class,
        CacheMetadataEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun pendingDocumentDao(): PendingDocumentDao
    abstract fun transactionsDao(): TransactionsDao
    abstract fun budgetsDao(): BudgetsDao
    abstract fun cacheMetadataDao(): CacheMetadataDao
    abstract fun readCacheDao(): ReadCacheDao
}
