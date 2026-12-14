package com.aifinancial.mobile.data.repository

import com.aifinancial.mobile.core.queue.PendingDocument
import com.aifinancial.mobile.core.queue.PendingDocumentStatus
import com.aifinancial.mobile.core.queue.QueueStateMachine
import com.aifinancial.mobile.core.queue.SyncOutcome
import com.aifinancial.mobile.data.local.CacheMetadataDao
import com.aifinancial.mobile.data.local.CacheMetadataEntity
import com.aifinancial.mobile.data.local.PendingDocumentDao
import com.aifinancial.mobile.data.local.toDomain
import com.aifinancial.mobile.data.local.toEntity
import com.aifinancial.mobile.data.remote.DocumentsApi
import com.aifinancial.mobile.pairing.AuthTokenStore
import java.io.File
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody

/**
 * The entire queue-draining decision loop for Stage 2
 * (specs/phases/stage-2-background-sync.md). [com.aifinancial.mobile.sync.DocumentSyncWorker]
 * is a thin WorkManager wrapper around [drainQueue] — all the actual logic
 * lives here, where it's testable against a fake [DocumentsApi] with no
 * Android dependency beyond Retrofit's own types.
 */
@Singleton
class DocumentSyncRepository @Inject constructor(
    private val dao: PendingDocumentDao,
    private val documentsApi: DocumentsApi,
    private val cacheMetadataDao: CacheMetadataDao,
    private val authTokenStore: AuthTokenStore,
) {

    /**
     * Attempts every [PendingDocumentStatus.QUEUED] row, including rows
     * that become QUEUED while this pass is running. The queue is re-read
     * after each upload because nothing else would pick those rows up:
     * [com.aifinancial.mobile.sync.SyncScheduler] drops a sync request made
     * while one is already running.
     *
     * Returns `true` if any attempted row is still
     * [PendingDocumentStatus.QUEUED] afterward (an
     * [SyncOutcome.AmbiguousNetworkFailure] leaves it that way) — the worker
     * uses this to ask WorkManager for a retry with backoff, since a
     * transient failure shouldn't need a new connectivity transition to be
     * tried again. Returns `false` with rows left QUEUED when this device
     * has no credentials: backing off can't fix that, only pairing can, and
     * pairing schedules its own sync.
     */
    suspend fun drainQueue(): Boolean {
        // Rows this pass already tried and left QUEUED, so each gets one
        // attempt per pass instead of spinning here. Rows that ended up
        // FAILED are deliberately not tracked: one can only be QUEUED again
        // because the user tapped Retry mid-pass, which is a new attempt.
        val leftQueued = mutableSetOf<String>()

        while (true) {
            // Checked before every upload, not just once: the backend can
            // reject this device's session partway through a pass, which
            // clears the stored tokens (see TokenAuthenticator and
            // DeviceRevocationInterceptor).
            if (!authTokenStore.isPaired()) return false

            val document = dao.getByStatus(PendingDocumentStatus.QUEUED.name)
                .firstOrNull { it.localId !in leftQueued }
                ?.toDomain()
                ?: break

            val updated = QueueStateMachine.applyOutcome(document, attemptUpload(document))
            dao.update(updated.toEntity())
            if (updated.status == PendingDocumentStatus.QUEUED) {
                leftQueued += updated.localId
            }
        }

        // Recorded even when the queue was empty: Stage 4's Settings screen
        // shows this as "last synced" for the whole app, and a pass that
        // confirmed there was nothing pending is still a real, just-happened
        // sync attempt, not a no-op worth hiding.
        cacheMetadataDao.upsert(CacheMetadataEntity(DOCUMENTS_CACHE_KEY, Instant.now().toEpochMilli()))

        return leftQueued.isNotEmpty()
    }

    /**
     * One upload attempt for one document. Never throws — every failure
     * mode becomes an explicit [SyncOutcome] for [QueueStateMachine] to
     * apply, per specs/architecture/overview.md's "never guesses success
     * from 'the request was sent'".
     */
    internal suspend fun attemptUpload(document: PendingDocument): SyncOutcome {
        val file = File(document.localFilePath)
        if (!file.exists()) {
            // Retrying this is never going to work — the file it would
            // upload no longer exists. A definite, user-actionable failure,
            // not an ambiguous one.
            return SyncOutcome.Rejected("Local file no longer exists")
        }

        val part = MultipartBody.Part.createFormData(
            "file",
            file.name,
            file.asRequestBody("image/jpeg".toMediaType()),
        )

        return try {
            val response = documentsApi.upload(part, idempotencyKey = document.localId)
            when {
                response.isSuccessful -> {
                    val body = response.body()
                        // A 2xx with no body is itself ambiguous: the server
                        // may have accepted it, but this client never
                        // learned the resulting document id. Leaving it
                        // QUEUED relies on the Idempotency-Key to make the
                        // inevitable retry safe rather than guessing success
                        // here without one.
                        ?: return SyncOutcome.AmbiguousNetworkFailure
                    SyncOutcome.Uploaded(remoteDocumentId = body.id)
                }

                // Also 4xx, but about the session or the moment, not this
                // document: the same upload can succeed later, unchanged.
                response.code() in RETRYABLE_CLIENT_ERRORS ->
                    SyncOutcome.AmbiguousNetworkFailure

                response.code() in 400..499 ->
                    SyncOutcome.Rejected("Upload rejected by server (HTTP ${response.code()})")

                else ->
                    // 5xx: the server told us something, but not whether our
                    // specific upload was processed. Treated the same as a
                    // network failure — retryable, never a guessed success.
                    SyncOutcome.AmbiguousNetworkFailure
            }
        } catch (_: IOException) {
            SyncOutcome.AmbiguousNetworkFailure
        }
    }

    private companion object {
        const val DOCUMENTS_CACHE_KEY = "documents"

        // Unauthorized, Forbidden, Request Timeout, Too Many Requests.
        // Marking a document FAILED for these made the user retry every
        // queued photo by hand after an expired session or a busy server.
        val RETRYABLE_CLIENT_ERRORS = setOf(401, 403, 408, 429)
    }
}
