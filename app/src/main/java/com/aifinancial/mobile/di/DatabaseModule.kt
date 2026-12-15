package com.aifinancial.mobile.di

import android.content.Context
import androidx.room.Room
import com.aifinancial.mobile.data.local.AppDatabase
import com.aifinancial.mobile.data.local.BudgetsDao
import com.aifinancial.mobile.data.local.CacheMetadataDao
import com.aifinancial.mobile.data.local.MIGRATION_1_2
import com.aifinancial.mobile.data.local.PendingDocumentDao
import com.aifinancial.mobile.data.local.ReadCacheDao
import com.aifinancial.mobile.data.local.TransactionsDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "aifinancial.db")
            // No fallbackToDestructiveMigration(), on purpose: this database
            // holds captured documents that exist nowhere else yet. If a
            // version bump ever lands without its migration, Room must throw
            // when it opens the database — a crash someone notices in
            // development — rather than quietly delete the user's queue.
            .addMigrations(MIGRATION_1_2)
            .build()

    @Provides
    fun providePendingDocumentDao(database: AppDatabase): PendingDocumentDao =
        database.pendingDocumentDao()

    @Provides
    fun provideTransactionsDao(database: AppDatabase): TransactionsDao =
        database.transactionsDao()

    @Provides
    fun provideBudgetsDao(database: AppDatabase): BudgetsDao =
        database.budgetsDao()

    @Provides
    fun provideCacheMetadataDao(database: AppDatabase): CacheMetadataDao =
        database.cacheMetadataDao()

    @Provides
    fun provideReadCacheDao(database: AppDatabase): ReadCacheDao =
        database.readCacheDao()
}
