package org.dom.iimodeli.core

import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.InputStream
import java.net.URI
import java.util.concurrent.TimeUnit

/** Durable errors contain no server body, URL query or credential values. */
@kotlinx.serialization.Serializable
enum class DownloadError { HTTP, AUTH_REQUIRED, NETWORK, SOURCE_CHANGED, HASH_MISMATCH, SIZE_MISMATCH, NO_SPACE, UNSAFE_ARCHIVE, UNSUPPORTED_ARCHIVE, LOCAL_UNAVAILABLE, STORAGE_IO, INVALID_PLAN }

class DownloadException(
    val code: DownloadError,
    cause: Throwable? = null,
    val retryAfterMillis: Long? = null,
) : RuntimeException(code.name, cause)

internal class HttpReply(
    private val response: Response,
) : AutoCloseable {
    val code: Int get() = response.code

    fun header(name: String): String? = response.header(name)?.takeIf { it.length <= 2048 }

    fun stream(): InputStream = response.body!!.byteStream()

    override fun close() {
        response.close()
    }
}

/** An isolated HTTP client: no process-global cookies/authentication, cache, transparent retries or redirects. */
internal class DownloadHttp(
    private val policy: DownloadPolicy,
    private val credentials: DownloadCredentials,
    private val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(policy.connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(policy.readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .build(),
) : AutoCloseable {
    fun open(
        source: TransferSource,
        offset: Long,
        validator: String?,
        active: (() -> Unit) -> Unit,
    ): HttpReply {
        var uri = URI(source.location)
        var authAllowed = true
        for (redirect in 0..5) {
            validateTransferUri(uri, policy.allowLoopbackHttp)
            val request =
                Request
                    .Builder()
                    .url(uri.toString())
                    .header("Accept-Encoding", "identity")
                    .header("Accept", "application/octet-stream")
            if (offset > 0 && validator != null) {
                request.header("Range", "bytes=$offset-")
                request.header("If-Range", validator)
            }
            if (source.credentialRef != null && authAllowed) {
                if (uri.scheme != "https") throw DownloadException(DownloadError.AUTH_REQUIRED)
                val token = credentials.token(source.credentialRef, origin(uri)) ?: throw DownloadException(DownloadError.AUTH_REQUIRED)
                if (token.length !in 1..8192 || token.any { it <= ' ' || it.code > 126 }) throw DownloadException(DownloadError.AUTH_REQUIRED)
                request.header("Authorization", "Bearer $token")
            }
            val call: Call = client.newCall(request.build())
            active { call.cancel() }
            val response = call.execute()
            try {
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    if (redirect == 5) throw DownloadException(DownloadError.HTTP)
                    val next = uri.resolve(response.header("Location") ?: throw DownloadException(DownloadError.HTTP))
                    validateTransferUri(next, policy.allowLoopbackHttp)
                    if (uri.scheme == "https" && next.scheme != "https") throw DownloadException(DownloadError.HTTP)
                    if (origin(uri) != origin(next)) authAllowed = false
                    response.close()
                    uri = next
                    continue
                }
                return HttpReply(response)
            } catch (e: Exception) {
                response.close()
                throw e
            }
        }
        throw DownloadException(DownloadError.HTTP)
    }

    override fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
