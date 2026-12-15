package com.aifinancial.mobile.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one place [DocumentSyncWorker] gets enqueued. Covers both triggers
 * specs/phases/stage-2-background-sync.md asks for with a single mechanism:
 * a network-constrained unique work request runs immediately if connectivity
 * is already present, and otherwise sits enqueued — surviving process death,
 * since WorkManager persists it — until WorkManager's own constraint
 * tracking sees connectivity return.
 */
@Singleton
class SyncScheduler @Inject constructor(@ApplicationContext private val context: Context) {

    fun scheduleSync() {
        val request = OneTimeWorkRequestBuilder<DocumentSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
            .build()

        // KEEP, not REPLACE: one sync at a time is enough, and replacing it
        // would cancel an upload in flight or discard retry backoff state.
        // KEEP drops this request outright if a sync already exists, so it is
        // only safe because that existing sync picks the new row up itself:
        // one still waiting (on connectivity/backoff) reads the queue when it
        // starts, and one already running re-reads it after every upload —
        // see DocumentSyncRepository.drainQueue, which must keep doing that.
        WorkManager.getInstance(context)
            .enqueueUniqueWork(SYNC_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    private companion object {
        const val SYNC_WORK_NAME = "document-sync"
    }
}
