package com.aifinancial.mobile.auth

import com.aifinancial.mobile.data.remote.AuthApi
import com.aifinancial.mobile.data.remote.dto.RefreshTokenRequest
import com.aifinancial.mobile.pairing.AuthTokenStore
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * Implements specs/architecture/api-integration.md's token-refresh contract
 * as an OkHttp `Authenticator`: transparent to every call site, triggered
 * only on a real `401`. OkHttp calls [authenticate] synchronously from a
 * connection-pool thread (never the main thread), so a blocking
 * [retrofit2.Call.execute] here is the correct, documented way to do this —
 * not a workaround.
 *
 * Refreshes are serialized: the backend's refresh token is single-use, and
 * the document and read-cache workers can both get a `401` at the same
 * moment. Sending the same refresh token twice would get the second call
 * rejected, which is indistinguishable from a revoked device and would force
 * re-pairing for no reason.
 */
@Singleton
class TokenAuthenticator @Inject constructor(
    private val authTokenStore: AuthTokenStore,
    private val authApi: AuthApi,
    private val sessionExpiryNotifier: SessionExpiryNotifier,
) : okhttp3.Authenticator {

    private val refreshLock = Any()

    override fun authenticate(route: Route?, response: Response): Request? {
        // OkHttp retries a 401 by calling this again on the new request's
        // own 401, if any — without this guard, a refresh that itself comes
        // back 401 (or a token the backend keeps rejecting) would loop
        // forever. One refresh attempt per original request, never more.
        if (responseChainLength(response) >= 2) {
            return null
        }

        return synchronized(refreshLock) { refreshAndRetry(response.request) }
    }

    /** Must only be called holding [refreshLock]. */
    private fun refreshAndRetry(failedRequest: Request): Request? {
        // Another request may have refreshed while this one waited for the
        // lock (or was still in flight). The refresh token this call would
        // have used is already spent, and the access token that replaced the
        // failed one is already stored — use that instead.
        val currentAccessToken = authTokenStore.getAccessToken()
        if (currentAccessToken != null && failedRequest.header("Authorization") != bearer(currentAccessToken)) {
            return failedRequest.withAccessToken(currentAccessToken)
        }

        val refreshToken = authTokenStore.getRefreshToken() ?: return null

        val refreshResponse = try {
            authApi.refresh(RefreshTokenRequest(refreshToken)).execute()
        } catch (_: IOException) {
            // A network failure *refreshing* is not the same as a revoked
            // device — leave tokens as-is so the next request gets a normal
            // chance to retry refresh too, rather than forcing re-pairing
            // over what might just be a flaky connection.
            return null
        }

        if (refreshResponse.code() in TRANSIENT_CLIENT_ERRORS || refreshResponse.code() >= 500) {
            // The server is busy or down; it said nothing about this refresh
            // token. Same as the IOException above: keep the tokens. Clearing
            // them here unpaired a healthy device over a single 503.
            return null
        }

        if (!refreshResponse.isSuccessful) {
            // The refresh token itself was rejected (expired, already
            // rotated, or the device was revoked) — per
            // specs/architecture/overview.md, this app does not try to
            // distinguish which; it just forces re-pairing.
            authTokenStore.clear()
            sessionExpiryNotifier.notifyExpired()
            return null
        }

        val body = refreshResponse.body() ?: return null
        authTokenStore.updateTokens(accessToken = body.accessToken, refreshToken = body.refreshToken)

        return failedRequest.withAccessToken(body.accessToken)
    }

    private fun Request.withAccessToken(accessToken: String): Request =
        newBuilder().header("Authorization", bearer(accessToken)).build()

    private fun bearer(accessToken: String): String = "Bearer $accessToken"

    private fun responseChainLength(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }

    private companion object {
        // Request Timeout, Too Many Requests.
        val TRANSIENT_CLIENT_ERRORS = setOf(408, 429)
    }
}
