package com.aifinancial.mobile.auth

import com.aifinancial.mobile.pairing.AuthTokenStore
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Test

/**
 * [DeviceRevocationInterceptor] implements OkHttp's `Interceptor` SPI
 * directly, so this mocks [Interceptor.Chain] rather than going through a
 * live HTTP call — exactly what `intercept` receives from OkHttp itself.
 * Mirrors [TokenAuthenticatorTest]'s style for the sibling 401 path.
 */
class DeviceRevocationInterceptorTest {

    private val authTokenStore = mockk<AuthTokenStore>(relaxed = true)
    private val sessionExpiryNotifier = mockk<SessionExpiryNotifier>(relaxed = true)
    private val interceptor = DeviceRevocationInterceptor(authTokenStore, sessionExpiryNotifier)

    private fun sampleRequest(): Request = Request.Builder().url("http://10.0.2.2:8080/api/documents").build()

    private fun responseWithCode(code: Int, request: Request = sampleRequest()): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .build()

    private fun chainReturning(response: Response): Interceptor.Chain {
        val chain = mockk<Interceptor.Chain>()
        every { chain.request() } returns response.request
        every { chain.proceed(any()) } returns response
        return chain
    }

    @Test
    fun `a 403 clears tokens and notifies session expiry`() {
        val chain = chainReturning(responseWithCode(403))

        val result = interceptor.intercept(chain)

        assertThat(result.code).isEqualTo(403)
        verify { authTokenStore.clear() }
        verify { sessionExpiryNotifier.notifyExpired() }
    }

    @Test
    fun `a successful response leaves tokens untouched`() {
        val chain = chainReturning(responseWithCode(200))

        interceptor.intercept(chain)

        verify(exactly = 0) { authTokenStore.clear() }
        verify(exactly = 0) { sessionExpiryNotifier.notifyExpired() }
    }

    @Test
    fun `a 401 is left for TokenAuthenticator -- this interceptor only reacts to 403`() {
        val chain = chainReturning(responseWithCode(401))

        interceptor.intercept(chain)

        verify(exactly = 0) { authTokenStore.clear() }
        verify(exactly = 0) { sessionExpiryNotifier.notifyExpired() }
    }
}
