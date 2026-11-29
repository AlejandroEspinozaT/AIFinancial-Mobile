package com.aifinancial.mobile.auth

import com.aifinancial.mobile.pairing.AuthTokenStore
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Interceptor
import okhttp3.Response

/**
 * OkHttp's `Authenticator` interface (see [TokenAuthenticator]) is only ever
 * invoked on a real `401` -- never on a `403`, which is what the backend's
 * `DeviceNotRevokedAuthorizationHandler` returns for a revoked device-scoped
 * token (an authorization-policy failure, not an authentication failure, per
 * ASP.NET Core convention). Device-scoped tokens are the only kind this app
 * ever holds -- it has no other authenticated flow that could fail a
 * resource-ownership or role check and get an unrelated `403` -- so any `403`
 * on an authenticated call means the device was revoked server-side. Forces
 * the same re-pairing response [TokenAuthenticator] already uses when a
 * refresh is rejected, rather than leaving the request to fail silently and
 * the user stuck looking at a dead screen with no path back to pairing (the
 * gap found during device-testing: revoking a device from Settings had no
 * visible effect on the still-paired device until its access token happened
 * to expire on its own).
 */
@Singleton
class DeviceRevocationInterceptor @Inject constructor(
    private val authTokenStore: AuthTokenStore,
    private val sessionExpiryNotifier: SessionExpiryNotifier,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (response.code == 403) {
            authTokenStore.clear()
            sessionExpiryNotifier.notifyExpired()
        }
        return response
    }
}
