package com.aifinancial.mobile.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Covers both halves of specs/phases/stage-3-offline-read-cache.md's
 * "periodic/triggered" requirement: [scheduleImmediate] for "the user just
 * opened a screen that reads this cache, and might be online right now",
 * [schedulePeriodic] for "keep the cache reasonably fresh in the
 * background even if no screen is open". Both share the same network
 * constraint and worker as [SyncScheduler] does for the write path.
 */
@Singleton
class ReadCacheSyncScheduler @Inject constructor(@ApplicationContext private val context: Context) {

    private val networkConstraint = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /**
     * [replacePending] = `true` is for right after pairing: an immediate
     * refresh enqueued before that (e.g. by Overview, under a session that
     * was then revoked) keeps failing without credentials and can be sitting
     * in WorkManager's exponential backoff for a long time. With `KEEP` the
     * new request would be dropped and the new account's cache would wait
     * for that backoff; `REPLACE` runs it as soon as there is a network.
     */
    fun scheduleImmediate(replacePending: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<ReadCacheSyncWorker>()
            .setConstraints(networkConstraint)
            .build()
        val policy = if (replacePending) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context)
            .enqueueUniqueWork(IMMEDIATE_WORK_NAME, policy, request)
    }

    fun schedulePeriodic() {
        val request = PeriodicWorkRequestBuilder<ReadCacheSyncWorker>(PERIODIC_INTERVAL_MINUTES, TimeUnit.MINUTES)
            .setConstraints(networkConstraint)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    private companion object {
        const val IMMEDIATE_WORK_NAME = "read-cache-sync-immediate"
        const val PERIODIC_WORK_NAME = "read-cache-sync-periodic"

        // WorkManager's own floor for PeriodicWorkRequest is 15 minutes;
        // twice that is a reasonable background-freshness target for data
        // that's also refreshed on-demand every time the Overview screen
        // opens (scheduleImmediate), not this cache's only path to freshness.
        const val PERIODIC_INTERVAL_MINUTES = 30L
    }
}
