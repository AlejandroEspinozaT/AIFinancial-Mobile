package com.aifinancial.mobile.ui.pairing

import com.aifinancial.mobile.auth.SessionExpiryNotifier
import com.aifinancial.mobile.core.pairing.PairingResult
import com.aifinancial.mobile.data.repository.PairingRepository
import com.aifinancial.mobile.sync.ReadCacheSyncScheduler
import com.aifinancial.mobile.sync.SyncScheduler
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Covers Stage 4's "handle server-initiated revocation gracefully": this
 * screen's *initial* state depends on whether it was reached because
 * [SessionExpiryNotifier] just forced re-pairing, not just the redeem flow
 * itself (already covered implicitly by [PairingRepository]'s own tests).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingViewModelTest {

    private val pairingRepository = mockk<PairingRepository>()
    private val syncScheduler = mockk<SyncScheduler>(relaxed = true)
    private val readCacheSyncScheduler = mockk<ReadCacheSyncScheduler>(relaxed = true)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `a normal launch starts Idle, with no revocation message`() {
        val sessionExpiryNotifier = SessionExpiryNotifier()

        val viewModel = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, sessionExpiryNotifier)

        assertThat(viewModel.uiState.value).isEqualTo(PairingUiState.Idle)
    }

    @Test
    fun `reaching this screen after a forced re-pairing shows why`() {
        val sessionExpiryNotifier = SessionExpiryNotifier()
        sessionExpiryNotifier.notifyExpired()

        val viewModel = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, sessionExpiryNotifier)

        assertThat(viewModel.uiState.value).isEqualTo(
            PairingUiState.Error("This device was removed from your account"),
        )
    }

    @Test
    fun `the revocation message does not resurface on a later pairing attempt`() {
        val sessionExpiryNotifier = SessionExpiryNotifier()
        sessionExpiryNotifier.notifyExpired()
        // First screen instance consumes the flag (as in the test above).
        PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, sessionExpiryNotifier)

        // A second instance -- e.g. the user backed out and reopened this
        // screen -- must not see the stale revocation reason again.
        val secondInstance = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, sessionExpiryNotifier)

        assertThat(secondInstance.uiState.value).isEqualTo(PairingUiState.Idle)
    }

    @Test
    fun `pairing successfully schedules a sync for documents queued while unpaired`() {
        coEvery { pairingRepository.redeem(any(), any()) } returns PairingResult.Paired(
            deviceId = "device-1",
            accessToken = "access",
            accessTokenExpiresAtEpochSeconds = 0,
            refreshToken = "refresh",
        )
        val viewModel = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, SessionExpiryNotifier())

        viewModel.onCodeScanned("code", "Pixel")

        assertThat(viewModel.uiState.value).isEqualTo(PairingUiState.Paired)
        verify(exactly = 1) { syncScheduler.scheduleSync() }
    }

    @Test
    fun `a failed pairing schedules nothing`() {
        coEvery { pairingRepository.redeem(any(), any()) } returns PairingResult.InvalidOrExpired
        val viewModel = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, SessionExpiryNotifier())

        viewModel.onCodeScanned("code", "Pixel")

        assertThat(viewModel.uiState.value).isInstanceOf(PairingUiState.Error::class.java)
        verify(exactly = 0) { syncScheduler.scheduleSync() }
        verify(exactly = 0) { readCacheSyncScheduler.scheduleImmediate(any()) }
    }

    @Test
    fun `pairing successfully refreshes the read cache for the new account right away`() {
        coEvery { pairingRepository.redeem(any(), any()) } returns PairingResult.Paired(
            deviceId = "device-1",
            accessToken = "access",
            accessTokenExpiresAtEpochSeconds = 0,
            refreshToken = "refresh",
        )
        val viewModel = PairingViewModel(pairingRepository, syncScheduler, readCacheSyncScheduler, SessionExpiryNotifier())

        viewModel.onCodeScanned("code", "Pixel")

        assertThat(viewModel.uiState.value).isEqualTo(PairingUiState.Paired)
        // REPLACE, not KEEP: a refresh left in backoff by the revoked
        // session must not delay the new account's first fill.
        verify(exactly = 1) { readCacheSyncScheduler.scheduleImmediate(replacePending = true) }
    }
}
