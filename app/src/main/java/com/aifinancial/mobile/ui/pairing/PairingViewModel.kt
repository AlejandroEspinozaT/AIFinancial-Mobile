package com.aifinancial.mobile.ui.pairing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aifinancial.mobile.auth.SessionExpiryNotifier
import com.aifinancial.mobile.core.pairing.PairingResult
import com.aifinancial.mobile.data.repository.PairingRepository
import com.aifinancial.mobile.sync.ReadCacheSyncScheduler
import com.aifinancial.mobile.sync.SyncScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface PairingUiState {
    data object Idle : PairingUiState
    data object Pairing : PairingUiState
    data object Paired : PairingUiState
    data class Error(val message: String) : PairingUiState
}

@HiltViewModel
class PairingViewModel @Inject constructor(
    private val pairingRepository: PairingRepository,
    private val syncScheduler: SyncScheduler,
    private val readCacheSyncScheduler: ReadCacheSyncScheduler,
    sessionExpiryNotifier: SessionExpiryNotifier,
) : ViewModel() {

    // Stage 4: if this screen was reached because TokenAuthenticator forced
    // re-pairing after the backend rejected a refresh, show a specific
    // reason instead of the Idle "scan a code" state — see
    // specs/phases/stage-4-device-management-and-polish.md.
    private val _uiState = MutableStateFlow<PairingUiState>(
        if (sessionExpiryNotifier.consumeRevocationFlag()) {
            PairingUiState.Error("This device was removed from your account")
        } else {
            PairingUiState.Idle
        },
    )
    val uiState: StateFlow<PairingUiState> = _uiState.asStateFlow()

    fun onCodeScanned(code: String, deviceName: String) {
        viewModelScope.launch {
            _uiState.value = PairingUiState.Pairing
            when (pairingRepository.redeem(code, deviceName)) {
                is PairingResult.Paired -> {
                    // Documents captured while unpaired are still QUEUED, and
                    // the sync worker gives up without asking for a retry
                    // when there are no credentials — so this is what sends
                    // them now, rather than at the next capture or app start.
                    syncScheduler.scheduleSync()
                    // PairingRepository just emptied the read cache; fill it
                    // with the new account's data while the device is still
                    // online, even if Overview is never opened before the
                    // user goes offline.
                    readCacheSyncScheduler.scheduleImmediate(replacePending = true)
                    _uiState.value = PairingUiState.Paired
                }
                PairingResult.InvalidOrExpired -> _uiState.value = PairingUiState.Error(
                    // Deliberately generic — see PairingRepository/specs/architecture/api-integration.md:
                    // this app does not guess at *why* a code failed beyond what the backend says.
                    "Code expired or already used — generate a new one in the web app",
                )
            }
        }
    }
}
