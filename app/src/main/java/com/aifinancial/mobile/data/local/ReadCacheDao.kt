package com.aifinancial.mobile.data.local

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/**
 * Clears Stage 3's read cache (`cached_transactions`, `cached_budgets`, and
 * their `cache_metadata` rows) as one unit. Used when the device is paired,
 * so data cached under the previous session never shows up under the new
 * one (see "Device verification findings" in
 * specs/phases/stage-3-offline-read-cache.md).
 *
 * Deliberately leaves `pending_documents` and the "documents" metadata row
 * alone: the offline capture queue is not re-fetchable from the backend,
 * unlike this cache.
 */
@Dao
interface ReadCacheDao {

    @Query("DELETE FROM cached_transactions")
    suspend fun deleteAllTransactions()

    @Query("DELETE FROM cached_budgets")
    suspend fun deleteAllBudgets()

    @Query("DELETE FROM cache_metadata WHERE cacheKey IN (:cacheKeys)")
    suspend fun deleteMetadata(cacheKeys: List<String>)

    /**
     * One transaction, so Overview's `Flow`s never see the rows gone while a
     * "Last updated" timestamp is still there, or the other way round.
     */
    @Transaction
    suspend fun clearReadCache() {
        deleteAllTransactions()
        deleteAllBudgets()
        deleteMetadata(listOf(TRANSACTIONS_CACHE_KEY, BUDGETS_CACHE_KEY))
    }

    companion object {
        // TransactionsCacheRepository and BudgetsCacheRepository use these as their CACHE_KEY.
        const val TRANSACTIONS_CACHE_KEY = "transactions"
        const val BUDGETS_CACHE_KEY = "budgets"
    }
}
