package github.rikacelery.v3.utils

import io.ktor.client.HttpClient

interface HttpClientProvider {
    fun direct(key: String, http1: Boolean = false, expectSuccess: Boolean = true): HttpClient
    fun proxied(key: String, http1: Boolean = false, expectSuccess: Boolean = true): HttpClient
    /** A client without automatic transport retry or redirect replay, for at-most-once paid calls. */
    fun singleShot(key: String, expectSuccess: Boolean = false): HttpClient = direct(key, expectSuccess = expectSuccess)

    /**
     * A proxied client whose TLS ClientHello and HTTP/2 SETTINGS are the browser profile from
     * impersonator-okhttp. Defaults to [proxied] so existing test providers keep their MockEngine.
     *
     * Do not combine this with [http1]: the browser fingerprint includes HTTP/2. Callers that use
     * this client must also read response bodies via `bodyAsChannel()` because its Ktor client
     * disables default transformers to preserve the browser's header order.
     */
    fun impersonated(key: String, expectSuccess: Boolean = true, cookieJarKey: String = key): HttpClient =
        proxied(key, http1 = false, expectSuccess = expectSuccess)

    /**
     * Seed cookies into an impersonated client's persistent jar. Two clients share cookies only
     * when they were created with the same [cookieJarKey].
     *
     * Returns true when the cookies were put into a jar. Returns false for provider fakes that do
     * not own a jar; the caller then has to keep sending the raw Cookie header itself.
     */
    suspend fun seedImpersonatedCookies(cookieJarKey: String, url: String, cookieHeader: String): Boolean = false

    /**
     * Drop [key]'s pooled connections so the next request dials fresh. Used after a request failed
     * in a way that may implicate the connection itself (a timeout on a pooled connection) and
     * when a room's streams end. Default no-op so test providers need no change.
     */
    fun evict(key: String) {}
}

object DefaultHttpClientProvider : HttpClientProvider {
    override fun direct(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient =
        ClientManager.getClient(key, http1, expectSuccess)

    override fun proxied(key: String, http1: Boolean, expectSuccess: Boolean): HttpClient =
        ClientManager.getProxiedClient(key, http1, expectSuccess)
    override fun singleShot(key: String, expectSuccess: Boolean): HttpClient =
        ClientManager.newSingleShotClient(key, expectSuccess)

    override fun impersonated(key: String, expectSuccess: Boolean, cookieJarKey: String): HttpClient =
        ClientManager.getImpersonatedClient(key, expectSuccess, cookieJarKey)

    override suspend fun seedImpersonatedCookies(
        cookieJarKey: String,
        url: String,
        cookieHeader: String
    ): Boolean = ClientManager.seedImpersonatedCookies(cookieJarKey, url, cookieHeader)

    override fun evict(key: String) = ClientManager.removeClient(key)
}
