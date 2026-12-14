package com.aifinancial.mobile.data.repository

import com.aifinancial.mobile.core.queue.PendingDocument
import com.aifinancial.mobile.core.queue.PendingDocumentStatus
import com.aifinancial.mobile.core.queue.SyncOutcome
import com.aifinancial.mobile.data.local.CacheMetadataDao
import com.aifinancial.mobile.data.local.PendingDocumentDao
import com.aifinancial.mobile.data.local.PendingDocumentEntity
import com.aifinancial.mobile.data.local.toEntity
import com.aifinancial.mobile.data.remote.DocumentsApi
import com.aifinancial.mobile.data.remote.dto.DocumentUploadResponseDto
import com.aifinancial.mobile.pairing.AuthTokenStore
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import retrofit2.Response

/**
 * Exercises specs/phases/stage-2-background-sync.md's queue-draining logic
 * against a fake [DocumentsApi] — success, a definite rejection, and the
 * ambiguous-network-failure case the idempotency design exists for.
 */
class DocumentSyncRepositoryTest {

    private val dao = FakePendingDocumentDao()
    private val documentsApi = mockk<DocumentsApi>()
    private val cacheMetadataDao = mockk<CacheMetadataDao>(relaxed = true)
    private val authTokenStore = mockk<AuthTokenStore> { every { isPaired() } returns true }
    private val repository = DocumentSyncRepository(dao, documentsApi, cacheMetadataDao, authTokenStore)
    private lateinit var tempFile: File

    @Before
    fun setUp() {
        tempFile = File.createTempFile("capture", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
    }

    @After
    fun tearDown() {
        tempFile.delete()
    }

    private fun document(localId: String = "local-1") = PendingDocument(
        localId = localId,
        localFilePath = tempFile.absolutePath,
        capturedAtUtc = Instant.now(),
        status = PendingDocumentStatus.QUEUED,
    )

    @Test
    fun `successful upload becomes Uploaded with the server's document id`() = runTest {
        coEvery { documentsApi.upload(any(), any()) } returns Response.success(DocumentUploadResponseDto(id = "remote-1"))

        val outcome = repository.attemptUpload(document())

        assertThat(outcome).isEqualTo(SyncOutcome.Uploaded(remoteDocumentId = "remote-1"))
    }

    @Test
    fun `upload sends the document's localId as the Idempotency-Key`() = runTest {
        coEvery { documentsApi.upload(any(), any()) } returns Response.success(DocumentUploadResponseDto(id = "remote-1"))

        repository.attemptUpload(document())

        coVerify { documentsApi.upload(any<MultipartBody.Part>(), idempotencyKey = "local-1") }
    }

    @Test
    fun `a 4xx about the document itself is a definite Rejected, not retried automatically`() = runTest {
        for (code in listOf(400, 413)) {
            coEvery { documentsApi.upload(any(), any()) } returns Response.error(code, "".toResponseBody(null))

            val outcome = repository.attemptUpload(document())

            assertWithMessage("HTTP $code").that(outcome).isInstanceOf(SyncOutcome.Rejected::class.java)
        }
    }

    @Test
    fun `a 5xx response is treated as ambiguous, not a rejection`() = runTest {
        coEvery { documentsApi.upload(any(), any()) } returns
            Response.error(503, "unavailable".toResponseBody(null))

        val outcome = repository.attemptUpload(document())

        assertThat(outcome).isEqualTo(SyncOutcome.AmbiguousNetworkFailure)
    }

    @Test
    fun `a network exception is ambiguous, never guessed as success or rejection`() = runTest {
        coEvery { documentsApi.upload(any(), any()) } throws IOException("connection reset")

        val outcome = repository.attemptUpload(document())

        assertThat(outcome).isEqualTo(SyncOutcome.AmbiguousNetworkFailure)
    }

    @Test
    fun `a missing local file is Rejected without ever calling the API`() = runTest {
        tempFile.delete()

        val outcome = repository.attemptUpload(document())

        assertThat(outcome).isInstanceOf(SyncOutcome.Rejected::class.java)
        coVerify(exactly = 0) { documentsApi.upload(any(), any()) }
    }

    @Test
    fun `an expired session, rate limit or request timeout is not the document's fault`() = runTest {
        for (code in listOf(401, 403, 408, 429)) {
            coEvery { documentsApi.upload(any(), any()) } returns Response.error(code, "".toResponseBody(null))

            val outcome = repository.attemptUpload(document())

            assertWithMessage("HTTP $code").that(outcome).isEqualTo(SyncOutcome.AmbiguousNetworkFailure)
        }
    }

    @Test
    fun `drainQueue persists the Uploaded outcome and reports nothing left queued`() = runTest {
        dao.insert(document().toEntity())
        coEvery { documentsApi.upload(any(), any()) } returns Response.success(DocumentUploadResponseDto(id = "remote-1"))

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isFalse()
        val row = dao.getById("local-1")
        assertThat(row?.status).isEqualTo(PendingDocumentStatus.UPLOADED.name)
        assertThat(row?.remoteDocumentId).isEqualTo("remote-1")
        coVerify(exactly = 1) { cacheMetadataDao.upsert(any()) }
    }

    @Test
    fun `drainQueue reports a row still queued after an ambiguous failure, attempted once`() = runTest {
        dao.insert(document().toEntity())
        coEvery { documentsApi.upload(any(), any()) } throws IOException("connection reset")

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isTrue()
        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.QUEUED.name)
        coVerify(exactly = 1) { documentsApi.upload(any(), any()) }
    }

    @Test
    fun `drainQueue keeps a rate-limited row queued and asks for a retry`() = runTest {
        dao.insert(document().toEntity())
        coEvery { documentsApi.upload(any(), any()) } returns Response.error(429, "".toResponseBody(null))

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isTrue()
        val row = dao.getById("local-1")
        assertThat(row?.status).isEqualTo(PendingDocumentStatus.QUEUED.name)
        assertThat(row?.failureReason).isNull()
    }

    @Test
    fun `drainQueue marks a validation error FAILED and asks for no retry`() = runTest {
        dao.insert(document().toEntity())
        coEvery { documentsApi.upload(any(), any()) } returns Response.error(400, "".toResponseBody(null))

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isFalse()
        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.FAILED.name)
    }

    @Test
    fun `one ambiguous failure does not block the rest of the queue`() = runTest {
        dao.insert(document(localId = "local-1").toEntity())
        dao.insert(document(localId = "local-2").toEntity())
        coEvery { documentsApi.upload(any(), "local-1") } throws IOException("connection reset")
        coEvery { documentsApi.upload(any(), "local-2") } returns
            Response.success(DocumentUploadResponseDto(id = "remote-2"))

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isTrue()
        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.QUEUED.name)
        assertThat(dao.statusOf("local-2")).isEqualTo(PendingDocumentStatus.UPLOADED.name)
        coVerify(exactly = 1) { documentsApi.upload(any(), "local-1") }
    }

    @Test
    fun `a document captured while a pass is running is uploaded by that same pass`() = runTest {
        dao.insert(document(localId = "local-1").toEntity())
        coEvery { documentsApi.upload(any(), "local-1") } coAnswers {
            dao.insert(document(localId = "captured-mid-pass").toEntity())
            Response.success(DocumentUploadResponseDto(id = "remote-1"))
        }
        coEvery { documentsApi.upload(any(), "captured-mid-pass") } returns
            Response.success(DocumentUploadResponseDto(id = "remote-2"))

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isFalse()
        assertThat(dao.statusOf("captured-mid-pass")).isEqualTo(PendingDocumentStatus.UPLOADED.name)
    }

    @Test
    fun `a rejected document the user retries mid-pass is attempted again in that same pass`() = runTest {
        dao.insert(document(localId = "local-1").toEntity())
        dao.insert(document(localId = "local-2").toEntity())
        coEvery { documentsApi.upload(any(), "local-1") } returnsMany listOf(
            Response.error(400, "".toResponseBody(null)),
            Response.success(DocumentUploadResponseDto(id = "remote-1")),
        )
        coEvery { documentsApi.upload(any(), "local-2") } coAnswers {
            DocumentCaptureRepository(dao).retry("local-1")
            Response.success(DocumentUploadResponseDto(id = "remote-2"))
        }

        repository.drainQueue()

        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.UPLOADED.name)
    }

    @Test
    fun `an unpaired device uploads nothing, keeps its queue and asks for no retry`() = runTest {
        every { authTokenStore.isPaired() } returns false
        dao.insert(document().toEntity())

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isFalse()
        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.QUEUED.name)
        coVerify(exactly = 0) { documentsApi.upload(any(), any()) }
        // Nothing was synced, so "last synced" must not claim otherwise.
        coVerify(exactly = 0) { cacheMetadataDao.upsert(any()) }
    }

    @Test
    fun `a session rejected mid-pass stops the pass with every row still queued`() = runTest {
        dao.insert(document(localId = "local-1").toEntity())
        dao.insert(document(localId = "local-2").toEntity())
        coEvery { documentsApi.upload(any(), any()) } coAnswers {
            // What TokenAuthenticator/DeviceRevocationInterceptor do before
            // the repository ever sees the response.
            every { authTokenStore.isPaired() } returns false
            Response.error(401, "".toResponseBody(null))
        }

        val anyStillQueued = repository.drainQueue()

        assertThat(anyStillQueued).isFalse()
        assertThat(dao.statusOf("local-1")).isEqualTo(PendingDocumentStatus.QUEUED.name)
        assertThat(dao.statusOf("local-2")).isEqualTo(PendingDocumentStatus.QUEUED.name)
        coVerify(exactly = 1) { documentsApi.upload(any(), any()) }
    }

    /**
     * Holds real rows rather than canned answers: what these tests are about
     * is [DocumentSyncRepository.drainQueue] noticing the queue *changing*
     * while it runs, which a fixed `getByStatus` result can't express.
     */
    private class FakePendingDocumentDao : PendingDocumentDao {
        private val rows = linkedMapOf<String, PendingDocumentEntity>()

        override suspend fun insert(entity: PendingDocumentEntity) {
            rows[entity.localId] = entity
        }

        override suspend fun update(entity: PendingDocumentEntity) {
            rows.replace(entity.localId, entity)
        }

        override fun observeAll(): Flow<List<PendingDocumentEntity>> = flowOf(rows.values.toList())

        override suspend fun getByStatus(status: String): List<PendingDocumentEntity> =
            rows.values.filter { it.status == status }

        override suspend fun getById(localId: String): PendingDocumentEntity? = rows[localId]

        fun statusOf(localId: String): String? = rows[localId]?.status
    }
}
