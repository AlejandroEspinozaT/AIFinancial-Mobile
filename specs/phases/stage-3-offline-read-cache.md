# Stage 3 — Offline-Readable Cache of Transactions/Budgets

**Goal:** a user can open the app with no connectivity and see their most
recently synced transactions and budgets — read-only, bounded, and never
presented as more current than it actually is.

**Current state:** Stages 1–2 give the app a working offline *write* path.
Nothing yet lets the user *read* anything from their account without a live
connection.

- [x] **Room schema**: `data/local/CachedTransactionEntity.kt` and
      `CachedBudgetEntity.kt` — a simple list/summary view's worth of fields
      (id, date, description, amount, currency, type, category for
      transactions; id, category, limit, spent, percent, exceeded for
      budgets), not a full replica. `CacheMetadataEntity.kt` records one
      "last successfully refreshed" timestamp per cache. `AppDatabase`
      bumped to version 2. This originally used
      `fallbackToDestructiveMigration()`, which wiped Stage 1's offline
      queue on upgrade; it is now a real `MIGRATION_1_2` — see Stage 2's
      "Device verification findings".
- [x] **Refresh-on-connectivity**: `sync/ReadCacheSyncWorker.kt`, a thin
      `@HiltWorker` wrapping `TransactionsCacheRepository.refresh()` and
      `BudgetsCacheRepository.refresh()`. `sync/ReadCacheSyncScheduler.kt`
      covers both halves of "periodic/triggered" with one worker: triggered
      immediately when `ui/overview/OverviewScreen.kt` opens
      (`OverviewViewModel.init`), and periodically every 30 minutes in the
      background (`AiFinancialApp.onCreate`) so the cache doesn't go stale
      just because the user never opens that screen. Reads
      (`observeTransactions`/`observeBudgets`) come from Room via `Flow`,
      exactly like Stage 1's write path — `OverviewViewModel` never touches
      `TransactionsApi`/`BudgetsApi` directly.
- [x] **Staleness is visible, not hidden**: `OverviewScreen.kt` shows
      "Last updated: &lt;timestamp&gt;" (or "never", before the first
      successful refresh) above both the budgets and transactions sections,
      unconditionally — never only when the list happens to be empty.
- [x] **No stale-write risk**: unchanged from the plan — this stage adds no
      edit path for a cached transaction/budget, so there's genuinely no
      conflict-resolution problem here.
- [x] **Tests**: `TransactionsCacheRepositoryTest` and
      `BudgetsCacheRepositoryTest` (3 cases each: a successful refresh
      atomically replaces the cache and records "last updated"; a failed
      HTTP response leaves the existing cache untouched; a network
      exception leaves it untouched — never a guessed partial write). Both
      DAOs' `replaceAll` default methods are `@Transaction`-scoped
      delete-then-insert, so a failure mid-refresh can't leave Room's `Flow`
      emitting a half-replaced list. Run in CI (`testDebugUnitTest`), not
      this sandbox (still can't build `:app` — see `CLAUDE.md`). **The
      manual offline walkthrough — confirm the cached screens actually
      render correctly in airplane mode after a real refresh — needs a real
      device/emulator and is explicitly pending**, not claimed here.

## Device verification findings

Running the app on an emulator (AVD `Medium_Phone_API_37.0`, local backend
with seeded transactions/budgets) found one bug that unit tests had not. It
is fixed, covered by tests, and the failing scenario was re-run on the
emulator with the fix in.

1. **The read cache outlived the session that filled it.** Steps: pair the
   device to account A and let the cache fill. Revoke the device on the
   backend. The app gets a 403, `DeviceRevocationInterceptor` clears only
   the tokens, and the app opens the pairing screen. Pair the same phone to
   account B, turn on airplane mode, and open Overview: B sees A's
   transactions and budgets, with A's "Last updated" time. They were
   replaced only once the device was back online. Unlinking from Settings
   did not have this bug, because `SettingsRepository.clearLocalState()`
   clears every table.

   Fix: `PairingRepository.redeem()` now clears the read cache on every
   successful pairing, through `ReadCacheDao.clearReadCache()`. In one Room
   transaction it deletes every row of `cached_transactions` and
   `cached_budgets`, plus the `cache_metadata` rows for "transactions" and
   "budgets". Overview then shows "Last updated: never" / "Not loaded yet"
   instead of another account's time. The cache is cleared before the new
   tokens are saved, so a refresh running under the new session cannot have
   its data deleted afterwards. A failed pairing clears nothing. The
   offline capture queue (`pending_documents` and the "documents" metadata
   row) is left alone on purpose. Unlike this cache, it cannot be fetched
   again from the backend. What should happen to it when the device is
   paired to a different account is still an open question for the owner.

   After a successful pairing, `PairingViewModel` also schedules a read-cache
   refresh (`ReadCacheSyncScheduler.scheduleImmediate(replacePending =
   true)`). The new account's cache then fills while the device is still
   online, even if Overview is never opened. The policy is `REPLACE`, not
   `KEEP`, because a refresh queued under the revoked session keeps failing
   without credentials and can sit in WorkManager's backoff. With `KEEP`,
   that stuck refresh would block the new one. Overview's own call still
   uses `KEEP`.

   Tests: `PairingRepositoryTest` checks that a successful pairing clears
   the cache, and does so before `saveTokens`. It also checks that a
   rejected code, a network failure, or an empty body clear nothing.
   `PairingViewModelTest` checks that only a successful pairing schedules
   the refresh.

Also fixed: Overview showed transaction amounts as a raw `Double`
(`32.9 BOB`). They now use two decimals (`32.90 BOB`), the same as budgets.

Checked on the emulator (with the fix unless noted):

- Online, opening Overview fills both sections and shows "Last updated".
  Budgets over their limit render in the error colour.
- Airplane mode + app force-stopped + reopened: Overview shows the cached
  data with the old "Last updated" time, unchanged after 60 s offline.
- Server-side changes made while offline (a transaction deleted, one added,
  a budget limit changed) appear after reconnecting with Overview open,
  without user action; the deleted transaction is gone.
- Backend stopped: the refresh fails (`Result.retry()`), the cache and its
  time stay untouched; once the backend is back, WorkManager's retry
  refreshes it by itself.
- The 30-minute periodic refresh is enqueued in WorkManager.
- Revoke A → pair B → airplane mode: B sees no data from A (before the fix,
  B saw all of A's data). Pairing back to A online fills the cache within
  seconds without opening Overview.

Not checked on a device: the "Not loaded yet" / "never" state right after
pairing while offline (the refresh after pairing always finished before
airplane mode could be turned on; covered by the clear-before-save unit
test instead). Not tested on a physical phone.

**Deliverable:** after at least one successful sync while online, a user can
enable airplane mode and still see a correct (if possibly stale, clearly
labeled) view of their transactions and budgets.

**Status: done, device-verified on an emulator** (see findings above).
Backend contracts (`TransactionDto`, `BudgetDto`, `PagedResult<T>`, the
`GET /api/transactions`/`GET /api/budgets` routes and their query params)
were read directly from `AIFinancial`'s actual current `main` branch, not
assumed. The device-level walkthrough above is the same category of
genuinely-pending, human/device-level work as Stage 1 and Stage 2's.
