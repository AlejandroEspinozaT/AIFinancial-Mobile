package com.aifinancial.mobile.auth

import com.aifinancial.mobile.data.remote.AuthApi
import com.aifinancial.mobile.data.remote.dto.RefreshTokenRequest
import com.aifinancial.mobile.data.remote.dto.RefreshTokenResponseDto
import com.aifinancial.mobile.pairing.AuthTokenStore
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Response as RetrofitResponse

/**
 * [TokenAuthenticator] implements OkHttp's synchronous `Authenticator` SPI
 * directly, so these construct real [Response]/[Request] objects rather than
 * going through a live HTTP call — exactly what `Authenticator.authenticate`
 * receives from OkHttp itself.
 */
class TokenAuthenticatorTest {

    private val authTokenStore = mockk<AuthTokenStore>(relaxed = true)
    private val authApi = mockk<AuthApi>()
    private val sessionExpiryNotifier = mockk<SessionExpiryNotifier>(relaxed = true)
    private val authenticator = TokenAuthenticator(authTokenStore, authApi, sessionExpiryNotifier)

    @Before
    fun setUp() {
        // The token the failed requests below were sent with, i.e. nobody
        // else has refreshed in the meantime.
        every { authTokenStore.getAccessToken() } returns "old-access"
    }

    private fun sampleRequest(): Request = Request.Builder()
        .url("http://10.0.2.2:8080/api/documents")
        .header("Authorization", "Bearer old-access")
        .build()

    /** Makes the mocked store remember tokens, for tests about more than one request. */
    private fun storeTokens(accessToken: String?, refreshToken: String?) {
        var storedAccess = accessToken
        var storedRefresh = refreshToken
        every { authTokenStore.getAccessToken() } answers { storedAccess }
        every { authTokenStore.getRefreshToken() } answers { storedRefresh }
        every { authTokenStore.updateTokens(any(), any()) } answers {
            storedAccess = firstArg()
            storedRefresh = secondArg()
        }
        every { authTokenStore.clear() } answers {
            storedAccess = null
            storedRefresh = null
        }
    }

    // No .body(...) here: OkHttp's real invariant is that a *prior* response
    // (one already consumed/replaced in a retry chain) must have a null
    // body -- Response.Builder.priorResponse() throws
    // IllegalArgumentException otherwise (found by CI, not assumed). This
    // helper is used both as the "current" response and as a prior one, so
    // it never sets a body at all; TokenAuthenticator never reads it.
    private fun unauthorizedResponse(request: Request = sampleRequest(), prior: Response? = null): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .apply { if (prior != null) priorResponse(prior) }
            .build()

    @Test
    fun `successful refresh retries the request with the new access token`() {
        every { authTokenStore.getRefreshToken() } returns "refresh-1"
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } returns RetrofitResponse.success(RefreshTokenResponseDto("new-access", "new-refresh"))
        every { authApi.refresh(RefreshTokenRequest("refresh-1")) } returns call

        val result = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(result?.header("Authorization")).isEqualTo("Bearer new-access")
        verify { authTokenStore.updateTokens("new-access", "new-refresh") }
    }

    @Test
    fun `a rejected refresh clears tokens and notifies session expiry`() {
        every { authTokenStore.getRefreshToken() } returns "refresh-1"
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } returns RetrofitResponse.error(400, "".toResponseBody(null))
        every { authApi.refresh(RefreshTokenRequest("refresh-1")) } returns call

        val result = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(result).isNull()
        verify { authTokenStore.clear() }
        verify { sessionExpiryNotifier.notifyExpired() }
    }

    @Test
    fun `a busy or failing server during refresh keeps the device paired`() {
        for (code in listOf(408, 429, 500, 503)) {
            every { authTokenStore.getRefreshToken() } returns "refresh-1"
            val call = mockk<Call<RefreshTokenResponseDto>>()
            every { call.execute() } returns RetrofitResponse.error(code, "".toResponseBody(null))
            every { authApi.refresh(RefreshTokenRequest("refresh-1")) } returns call

            assertThat(authenticator.authenticate(null, unauthorizedResponse())).isNull()
        }

        verify(exactly = 0) { authTokenStore.clear() }
        verify(exactly = 0) { sessionExpiryNotifier.notifyExpired() }
    }

    @Test
    fun `no refresh token stored means no attempt and no retry`() {
        every { authTokenStore.getRefreshToken() } returns null

        val result = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(result).isNull()
        verify(exactly = 0) { authApi.refresh(any()) }
    }

    @Test
    fun `already retried once gives up without a second refresh attempt`() {
        val first = unauthorizedResponse()
        val second = unauthorizedResponse(prior = first)

        val result = authenticator.authenticate(null, second)

        assertThat(result).isNull()
        verify(exactly = 0) { authApi.refresh(any()) }
    }

    @Test
    fun `a 401 for a token that was already replaced retries with the current one, without refreshing again`() {
        storeTokens("old-access", "refresh-1")
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } returns RetrofitResponse.success(RefreshTokenResponseDto("new-access", "new-refresh"))
        every { authApi.refresh(any()) } returns call

        val first = authenticator.authenticate(null, unauthorizedResponse())
        val second = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(first?.header("Authorization")).isEqualTo("Bearer new-access")
        assertThat(second?.header("Authorization")).isEqualTo("Bearer new-access")
        verify(exactly = 1) { authApi.refresh(any()) }
    }

    @Test
    fun `two simultaneous 401s spend the single-use refresh token only once`() {
        storeTokens("old-access", "refresh-1")
        val refreshStarted = CountDownLatch(1)
        val finishRefresh = CountDownLatch(1)
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } answers {
            refreshStarted.countDown()
            finishRefresh.await(5, TimeUnit.SECONDS)
            RetrofitResponse.success(RefreshTokenResponseDto("new-access", "new-refresh"))
        }
        every { authApi.refresh(any()) } returns call
        val executor = Executors.newFixedThreadPool(2)

        try {
            val first = executor.submit(Callable { authenticator.authenticate(null, unauthorizedResponse()) })
            assertThat(refreshStarted.await(5, TimeUnit.SECONDS)).isTrue()
            // Arrives while the first refresh is still in flight, and gets
            // time to reach the lock before that refresh is let go.
            val second = executor.submit(Callable { authenticator.authenticate(null, unauthorizedResponse()) })
            Thread.sleep(200)
            finishRefresh.countDown()

            assertThat(first.get(5, TimeUnit.SECONDS)?.header("Authorization")).isEqualTo("Bearer new-access")
            assertThat(second.get(5, TimeUnit.SECONDS)?.header("Authorization")).isEqualTo("Bearer new-access")
            verify(exactly = 1) { authApi.refresh(any()) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a 401 arriving after a rejected refresh does not try or notify again`() {
        storeTokens("old-access", "refresh-1")
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } returns RetrofitResponse.error(400, "".toResponseBody(null))
        every { authApi.refresh(any()) } returns call

        authenticator.authenticate(null, unauthorizedResponse())
        val second = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(second).isNull()
        verify(exactly = 1) { authApi.refresh(any()) }
        verify(exactly = 1) { sessionExpiryNotifier.notifyExpired() }
    }

    @Test
    fun `a network failure while refreshing keeps the tokens`() {
        storeTokens("old-access", "refresh-1")
        val call = mockk<Call<RefreshTokenResponseDto>>()
        every { call.execute() } throws IOException("connection reset")
        every { authApi.refresh(any()) } returns call

        val result = authenticator.authenticate(null, unauthorizedResponse())

        assertThat(result).isNull()
        verify(exactly = 0) { authTokenStore.clear() }
        verify(exactly = 0) { sessionExpiryNotifier.notifyExpired() }
    }
}
