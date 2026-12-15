# Stage 2 — Background Sync

**Goal:** every `QUEUED` document from Stage 1 actually reaches the backend,
automatically, whenever connectivity allows — without the user having to
open the app or tap anything, and without ever double-uploading a document
because a previous attempt's result was ambiguous.

**Current state (audited, not assumed):** Stage 1 leaves documents captured
and durably queued, but nothing sends them anywhere. This stage is the
other half of the mechanism described in `specs/architecture/overview.md`'s
offline write path.

- [x] **Token refresh**: `auth/TokenAuthenticator.kt` implements the OkHttp
      `Authenticator` described in `api-integration.md` — a `401` triggers
      one refresh attempt via `POST /api/auth/refresh` (through a dedicated,
      non-authenticated `Retrofit`/`OkHttpClient` pair — see
      `di/Qualifiers.kt` — so the refresh call itself can never recurse back
      into this same authenticator), persists the rotated token pair
      (`AuthTokenStore.updateTokens`), and retries the original request once.
      A rejected refresh clears local tokens (`AuthTokenStore.clear`) and
      emits through `auth/SessionExpiryNotifier.kt`, which `ui/AppNavHost.kt`
      collects to force navigation back to the pairing screen from whatever
      screen is open. Verified against real backend contracts read directly
      from `AIFinancial`'s current `main` (`AuthController.Refresh`,
      `RefreshTokenRequest`, `AuthResultDto`), not assumed from the spec doc
      alone — that doc undersold what the backend already exposes (see Docs
      below).
- [x] **Sync worker**: `sync/DocumentSyncWorker.kt`, a `@HiltWorker`
      `CoroutineWorker` that is a thin wrapper around
      `DocumentSyncRepository.drainQueue()` — all decision logic lives in the
      repository, none in the worker, mirroring the backend's own
      controllers-stay-thin rule. `sync/SyncScheduler.kt` enqueues it as
      network-constrained unique work (`enqueueUniqueWork` +
      `ExistingWorkPolicy.KEEP`) from four places: right after a successful
      capture, after a manual retry, after a successful pairing (documents
      captured while unpaired), and once at app startup
      (`AiFinancialApp.onCreate`) to catch anything left over from a
      previous process. `KEEP` drops a request made while a sync already
      exists, which is only safe because a running pass re-reads the queue
      after every upload (see queue draining below). This single mechanism covers both triggers the
      checklist originally asked for as if they needed separate code: if
      connectivity is already present it runs immediately; if not, the
      enqueued request (which WorkManager persists across process death)
      simply waits until WorkManager's own constraint tracking sees
      connectivity return — no separate connectivity listener needed.
- [x] **Queue draining logic**: `data/repository/DocumentSyncRepository.kt`.
      For each `QUEUED` row: a 2xx response (200 *or* 202 — the backend
      returns 200 for its own duplicate-hash short-circuit, 202 for a fresh
      upload; both are `Uploaded` here) → `UPLOADED` with the server's
      document id; a 4xx about the document itself (e.g. 400, 413) → a
      definite `Rejected` (`FAILED`, user-retryable); a 401/403/408/429
      (about the session or the moment, not the document), a 5xx, an
      `IOException`, or a 2xx with no parseable body → never guessed as
      success — `AmbiguousNetworkFailure`, leaves the row `QUEUED` for the
      next pass. Each row is attempted at most once per pass unless the
      user retries it, and the queue is re-read after every upload so rows
      that arrive mid-pass go out in that same pass. The worker returns
      `Result.retry()` when an attempted row is still `QUEUED` after a
      pass, so a transient 5xx gets WorkManager's own backoff retry without
      waiting for a fresh connectivity transition. With no stored access
      token (unpaired, or the session was rejected mid-pass) nothing is
      uploaded, rows stay `QUEUED`, and no retry is requested: only pairing
      can fix that, and it schedules its own sync.
- [x] **Idempotency**: every upload attempt sends
      `Idempotency-Key: <PendingDocument.localId>` (`DocumentsApi.upload`).
      This turned out to be a *more* precise mechanism than the spec doc
      assumed was the only option: reading the real backend source
      (`Api/Filters/IdempotencyActionFilter.cs`) during this stage's
      implementation found that `POST /api/documents` already has a
      purpose-built, opt-in idempotency-key cache (24h TTL, scoped per user
      + route + key) specifically for this "client retried after an
      ambiguous result" case — a retried request with the same key replays
      the original response instead of re-running the upload. The backend's
      byte-hash dedupe (`UploadDocumentCommandHandler.GetByHashAsync`) is
      still there as a second, independent backstop, exactly as this doc
      originally said — it's just no longer this app's *primary* mechanism.
- [x] **Manual retry**: already wired in Stage 1's `CaptureScreen`/
      `CaptureViewModel.onRetry` — Stage 2 adds the missing half: a retry now
      also calls `SyncScheduler.scheduleSync()`, so the re-enqueued row is
      actually attempted again promptly instead of waiting for an unrelated
      trigger.
- [x] **Tests**: `DocumentSyncRepositoryTest` (success incl. the
      Idempotency-Key header, which 4xx codes are a rejection and which
      are not, a 5xx and an `IOException` both treated as ambiguous — never
      guessed — a missing local file, and `drainQueue`'s persistence,
      retry signal, mid-pass arrivals and no-credentials behavior) and
      `TokenAuthenticatorTest` (successful refresh retries with the new
      token, concurrent 401s refresh only once, a rejected refresh clears
      tokens and notifies expiry, a network failure keeps them, no stored
      refresh token means no attempt, and the one-retry-only guard).
      Both run in CI (`testDebugUnitTest`), not this sandbox, which still
      cannot build `:app` at all (see `CLAUDE.md`). `offline-review`'s
      "accumulate several queued items offline, then restore connectivity"
      scenario was run on an emulator; see "Device verification findings"
      below.

## Device verification findings

Running the app on an emulator (`Medium_Phone_API_37.0`) against the real
local backend, with a small fault-injecting proxy in between, found five
bugs that unit tests against fakes had not. All five are fixed, covered by
tests, and the scenarios were re-run on the emulator with the fixes in.

1. **An app upgrade deleted the offline queue.** Upgrading an install on
   database v1 with 6 `QUEUED` rows left 0 rows, because `DatabaseModule`
   used `fallbackToDestructiveMigration()`. Fixed with a real
   `MIGRATION_1_2` (`data/local/Migrations.kt`) and no destructive
   fallback: a missing migration now crashes instead of losing data.
   Schemas are exported to `app/schemas/` and committed.
   `AppDatabaseMigrationTest` is instrumented, so it needs a
   device/emulator; CI does not run it.
2. **Session and rate-limit errors permanently failed documents.** Every
   4xx counted as a rejection, so an expired session (401) or the backend's
   rate limiter (429) turned each queued photo `FAILED` until it was
   retried by hand. 401/403/408/429 now leave the row `QUEUED`, uploads
   stop while there are no credentials, and a successful pairing schedules
   a sync. Documents an older build already marked `FAILED` this way still
   need a manual retry.
3. **A document captured during a sync pass stayed `QUEUED`.** The pass read
   the queue once at the start, while `KEEP` dropped the sync request made
   by the new capture. `drainQueue` now re-reads the queue after every
   upload.
4. **Two workers could spend the same refresh token** (seen on device as two
   simultaneous refresh calls; the resulting forced re-pairing was not
   reproduced). The backend's refresh token is single-use, so the second
   call could be rejected and force re-pairing for no reason.
   `TokenAuthenticator` now serializes refreshes and reuses a token that
   another request already renewed.
5. **One 5xx or 429 while refreshing unpaired the device.** Any non-2xx from
   `POST /api/auth/refresh` cleared the tokens and showed "This device was
   removed from your account". 408/429/5xx now keep them, like a network
   failure; only a real rejection forces re-pairing.

Scenarios run on the emulator, all passing with the fixes:

- Several captures in airplane mode, then reconnecting with the app in the
  background, and again with its process killed: all uploaded, once each.
- Response lost after the server accepted the upload, and an upload slower
  than the client timeout: retried, no duplicate on the backend.
- 503 and 429 on upload, 503 on refresh: row stays `QUEUED`, then uploads.
- Expired access token with the document and read-cache workers running at
  once: one refresh call.
- Device revoked with a document queued: the row stays `QUEUED` and uploads
  by itself after re-pairing.
- In-place upgrade from database v1 with 6 queued documents: all 6 kept and
  uploaded. `AppDatabaseMigrationTest` passes on the emulator.

Known limits: a sync already waiting out a long backoff is not brought
forward by a new capture (`KEEP`), and a row inserted in the instant between
the last queue read and the worker finishing waits for the next trigger.

**Deliverable:** capture several documents in airplane mode, restore
connectivity, and watch all of them transition from `QUEUED` to `UPLOADED`
without opening the app — and confirm in the AIFinancial web app that they
actually arrived, exactly once each.

**Status: done, device-verified on an emulator** (not on a physical phone).
See "Device verification findings" above for what was run and what it found.
