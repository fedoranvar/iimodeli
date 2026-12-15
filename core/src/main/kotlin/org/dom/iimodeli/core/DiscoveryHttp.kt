package org.dom.iimodeli.core

import kotlinx.serialization.Serializable
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@Serializable internal data class DiscoveryReply(
    val body: String,
    val next: String?,
    val fetchedAt: Long,
    val cached: Boolean = false,
    val warning: String? = null,
)

/** Bounded per-owner last-good cache. Exact endpoint and credential alias isolate mirrors/accounts. No redirects/auth leakage. */
internal class DiscoveryHttp(
    root: Path,
    private val endpoint: String,
    private val credentialRef: String?,
    private val credentials: DownloadCredentials,
    private val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build(),
) : AutoCloseable {
    private val directory = AtomicDirectory(root)
    private var blockedUntil = 0L

    @Synchronized fun get(
        url: String,
        binary: Boolean = false,
    ): DiscoveryReply {
        validate(url)
        val maxBytes = if (binary) 4 * 1024 * 1024 else 1024 * 1024
        val key = sha256((url + "\n" + credentialRef.orEmpty() + if (binary) "\nbinary" else "").toByteArray()) + ".json"
        val old = directory.locked { directory.read(key)?.let { runCatching { Wire.decode<DiscoveryReply>(it) }.getOrNull() } }
        val now = System.currentTimeMillis()
        if (old != null && now - old.fetchedAt in 0..300_000) return old.copy(cached = true)
        try {
            if (now < blockedUntil) throw DiscoveryException("RATE_LIMIT", (blockedUntil - now + 999) / 1000)
            val request =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .header("Accept-Encoding", "identity")
            credentialRef?.let {
                val token = credentials.token(it, origin(URI(endpoint))) ?: throw DiscoveryException("AUTH_REQUIRED")
                require(token.length in 1..8192 && token.all { c -> c > ' ' && c.code <= 126 })
                request.header("Authorization", "Bearer $token")
            }
            val reply =
                client.newCall(request.build()).execute().use { response ->
                    if (response.code != 200) {
                        if (response.code == 429 || response.code == 503) {
                            val seconds = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 86400) ?: 60
                            blockedUntil = now + seconds * 1000
                            throw DiscoveryException("RATE_LIMIT", seconds)
                        }
                        throw DiscoveryException(if (response.code in setOf(401, 403)) "AUTH_REQUIRED" else "HTTP_${response.code}")
                    }
                    val body = response.body ?: throw DiscoveryException("EMPTY_REPLY")
                    val bytes =
                        body.byteStream().use { input ->
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0 || output.size() + count > maxBytes) throw DiscoveryException("RESPONSE_TOO_LARGE")
                                output.write(buffer, 0, count)
                            }
                            output.toByteArray()
                        }
                    if (bytes.size > maxBytes) throw DiscoveryException("RESPONSE_TOO_LARGE")
                    val next = response.header("Link")?.let { Regex("<([^>]+)>;\\s*rel=\"next\"").find(it)?.groupValues?.get(1) }
                    next?.let {
                        validate(it)
                        require(URI(it).rawPath == URI(url).rawPath)
                    }
                    val text =
                        if (binary) {
                            java.util.Base64
                                .getEncoder()
                                .encodeToString(bytes)
                        } else {
                            String(bytes, Charsets.UTF_8)
                        }
                    if (!binary && URI(url).path.startsWith("/api/")) {
                        JsonGuard(text).check()
                        val element = Wire.json.parseToJsonElement(text)
                        require(element is kotlinx.serialization.json.JsonArray || element is kotlinx.serialization.json.JsonObject)
                        if (element is kotlinx.serialization.json.JsonObject && "error" in element) throw DiscoveryException("INVALID_REPLY")
                    }
                    DiscoveryReply(text, next, now)
                }
            // JSON/README parsing is done by the provider; transport cache never changes the trusted catalog.
            if (!binary || reply.body.length <= 1_400_000) {
                directory.locked {
                    directory.write(key, Wire.encode(reply))
                    Files.list(directory.root).use { paths ->
                        paths
                            .filter { it.fileName.toString().matches(Regex("[a-f0-9]{64}\\.json")) }
                            .sorted(compareByDescending { Files.getLastModifiedTime(it).toMillis() })
                            .skip(128)
                            .forEach { Files.deleteIfExists(it) }
                    }
                }
            }
            return reply
        } catch (e: Exception) {
            if (old != null) return old.copy(cached = true, warning = (e as? DiscoveryException)?.reason ?: "NETWORK")
            if (e is DiscoveryException) throw e
            throw DiscoveryException("NETWORK")
        }
    }

    fun validate(url: String) {
        val uri = URI(url)
        validateTransferUri(uri, false)
        require(origin(uri) == origin(URI(endpoint)) && uri.rawPath.startsWith("/") && url.length <= 8192)
    }

    override fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
