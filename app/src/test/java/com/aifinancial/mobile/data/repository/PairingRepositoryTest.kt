package com.aifinancial.mobile.data.repository

import com.aifinancial.mobile.core.pairing.PairingResult
import com.aifinancial.mobile.data.local.ReadCacheDao
import com.aifinancial.mobile.data.remote.DevicesApi
import com.aifinancial.mobile.data.remote.dto.DeviceAuthResponseDto
import com.aifinancial.mobile.pairing.AuthTokenStore
import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import retrofit2.Response

/**
 * Covers the read-cache half of pairing (see "Device verification findings"
 * in specs/phases/stage-3-offline-read-cache.md): a revoked device keeps its
 * cache and can be paired to a different account, so every successful
 * pairing must clear it before the new session's tokens exist. A failed
 * pairing changes nothing.
 */
class PairingRepositoryTest {

    private val devicesApi = mockk<DevicesApi>()
    private val authTokenStore = mockk<AuthTokenStore>(relaxed = true)
    private val readCacheDao = mockk<ReadCacheDao>(relaxed = true)
    private val repository = PairingRepository(devicesApi, authTokenStore, readCacheDao)

    private fun authResponse() = DeviceAuthResponseDto(
        deviceId = "device-b",
        email = "b@example.com",
        accessToken = "access-b",
        expiresAtUtc = "2026-01-01T00:00:00Z",
        refreshToken = "refresh-b",
        refreshTokenExpiresAtUtc = "2026-02-01T00:00:00Z",
    )

    @Test
    fun `a successful pairing clears the read cache before saving the new tokens`() = runTest {
        coEvery { devicesApi.redeemPairingCode(any()) } returns Response.success(authResponse())

        val result = repository.redeem("code", "Pixel")

        assertThat(result).isInstanceOf(PairingResult.Paired::class.java)
        coVerifyOrder {
            readCacheDao.clearReadCache()
            authTokenStore.saveTokens(
                deviceId = "device-b",
                deviceName = "Pixel",
                email = "b@example.com",
                accessToken = "access-b",
                refreshToken = "refresh-b",
            )
        }
        coVerify(exactly = 1) { readCacheDao.clearReadCache() }
    }

    @Test
    fun `a rejected code leaves the read cache and tokens untouched`() = runTest {
        coEvery { devicesApi.redeemPairingCode(any()) } returns Response.error(400, "".toResponseBody(null))

        val result = repository.redeem("code", "Pixel")

        assertThat(result).isEqualTo(PairingResult.InvalidOrExpired)
        coVerify(exactly = 0) { readCacheDao.clearReadCache() }
        verify(exactly = 0) { authTokenStore.saveTokens(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a network failure leaves the read cache and tokens untouched`() = runTest {
        coEvery { devicesApi.redeemPairingCode(any()) } throws IOException("offline")

        val result = repository.redeem("code", "Pixel")

        assertThat(result).isEqualTo(PairingResult.InvalidOrExpired)
        coVerify(exactly = 0) { readCacheDao.clearReadCache() }
        verify(exactly = 0) { authTokenStore.saveTokens(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a successful response with no body leaves the read cache untouched`() = runTest {
        coEvery { devicesApi.redeemPairingCode(any()) } returns Response.success(null)

        val result = repository.redeem("code", "Pixel")

        assertThat(result).isEqualTo(PairingResult.InvalidOrExpired)
        coVerify(exactly = 0) { readCacheDao.clearReadCache() }
    }
}
