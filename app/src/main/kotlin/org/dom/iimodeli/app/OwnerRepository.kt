package org.dom.iimodeli.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import org.dom.iimodeli.core.*
import org.dom.iimodeli.provider.*
import org.dom.iimodeli.sdk.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest

class ModelApplication :
    Application(),
    DownloadOwner {
    val repository by lazy { OwnerRepository(this) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(NativeModelTheme())
    }

    override fun downloadEngine(): DownloadEngine = repository.engine
}

data class OwnerSnapshot(
    val catalog: List<CatalogEntry>,
    val installed: List<InstalledModel>,
    val jobs: List<DownloadSnapshot>,
    val clients: List<OwnerClient>,
    val usage: SpaceUsage,
)

/** Only owner coordination and Android IO. Validation, mapping, transfer and installation stay in Core. */
class OwnerRepository(
    val context: Context,
) {
    val prefs = context.getSharedPreferences("gui", Context.MODE_PRIVATE)
    val store = ProviderStore.get(context)
    private val catalogGate = Any()
    private val registry = ModelRegistry(File(context.noBackupFilesDir, "catalog").canonicalFile.toPath()).also { it.addBundled() }
    private val mobilePolicy = context.getSharedPreferences("download-policy", Context.MODE_PRIVATE).also { if (!it.contains("allow-metered")) check(it.edit().putBoolean("allow-metered", false).commit()) }
    val engine = store.downloads(DownloadPolicy(allowLoopbackHttp = BuildConfig.DEBUG))

    init {
        engine.setParallelism(prefs.getInt("parallelism", 2))
        check(
            context
                .getSharedPreferences("download-policy", Context.MODE_PRIVATE)
                .edit()
                .putString("language", prefs.getString("language", "ru"))
                .commit(),
        )
    }

    private var discoveryInstance: HuggingFaceDiscovery? = null
    private var discoveryConfiguration: String? = null

    @Synchronized fun discovery(): HuggingFaceDiscovery {
        val endpoint = prefs.getString("discovery-endpoint", "https://huggingface.co")!!
        val alias = prefs.getString("credential:${origin(endpoint)}", null)
        val configuration = "$endpoint\n$alias"
        if (configuration != discoveryConfiguration) {
            discoveryInstance?.close()
            discoveryInstance = HuggingFaceDiscovery(File(context.noBackupFilesDir, "discovery").canonicalFile.toPath(), endpoint, alias, AndroidDownloadCredentials(context))
            discoveryConfiguration = configuration
        }
        return discoveryInstance!!
    }

    fun discoveryEndpoint(value: String) {
        HuggingFaceDiscovery(File(context.noBackupFilesDir, "discovery").canonicalFile.toPath(), value).close()
        set("discovery-endpoint", value.trimEnd('/'))
    }

    fun query(query: ModelQuery = ModelQuery()): List<CatalogEntry> = synchronized(catalogGate) { registry.query(query) }

    fun snapshot() = OwnerSnapshot(query(), store.installedModels(), engine.snapshots(), store.clients(), store.spaceUsage())

    fun set(
        key: String,
        value: String,
    ) {
        check(prefs.edit().putString(key, value).commit())
        if (key == "language") {
            check(
                context
                    .getSharedPreferences("download-policy", Context.MODE_PRIVATE)
                    .edit()
                    .putString("language", value)
                    .commit(),
            )
        }
    }

    fun plan(entry: CatalogEntry): DownloadPlan {
        val mirrors =
            entry.manifest.sources.associate {
                it.id to
                    prefs
                        .getString("mirror:${it.url}", "")
                        .orEmpty()
                        .lines()
                        .filter(String::isNotBlank)
            }
        val creds =
            entry.manifest.sources
                .flatMap { listOf(it.url) + it.mirrors + mirrors[it.id].orEmpty() }
                .distinct()
                .mapNotNull { url -> prefs.getString("credential:${origin(url)}", null)?.let { url to it } }
                .toMap()
        return DownloadPlans.fromEntry(entry, creds, mirrors)
    }

    fun enqueue(plan: DownloadPlan): String = engine.enqueue(plan)

    fun forget(model: InstalledModel) = store.forget(model.manifestSha256)

    fun catalog(uri: Uri) {
        val bytes = read(uri, ManifestValidation.MAX_BYTES)
        val catalog = CatalogCodec.parse(bytes)
        require(catalog.publisher.startsWith("user.")) { "USER_NAMESPACE_REQUIRED" }
        synchronized(catalogGate) { registry.update(CatalogOrigin(catalog.publisher, catalog.publisher, SourceTrust.USER), bytes) }
    }

    fun manifest(uri: Uri): CatalogEntry {
        val model = ManifestCodec.parse(read(uri, ManifestValidation.MAX_BYTES))
        val existing = synchronized(catalogGate) { registry.find(model.key) }
        if (existing != null && ManifestCodec.encode(existing.manifest).contentEquals(ManifestCodec.encode(model))) return existing
        require(model.key.publisher.startsWith("user.")) { "USER_NAMESPACE_REQUIRED" }
        return CatalogEntry(model, CatalogOrigin(model.key.publisher, model.key.publisher, SourceTrust.USER))
    }

    fun read(
        uri: Uri,
        max: Int,
    ): ByteArray =
        context.contentResolver.openInputStream(uri)!!.use {
            bounded(it, max)
        }

    private fun bounded(
        input: java.io.InputStream,
        max: Int,
    ): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0 && output.size() + n <= max) { "LIMIT_EXCEEDED" }
            output.write(buffer, 0, n)
        }
        return output.toByteArray()
    }

    fun retain(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun localFiles(
        entry: CatalogEntry,
        uris: List<Uri>,
    ): DownloadPlan {
        require(uris.size == entry.manifest.files.size)
        return DownloadPlan(
            entry,
            entry.manifest.files.zip(uris).mapIndexed { index, (file, uri) ->
                DownloadArtifact("file$index", file.size, file.sha256, listOf(TransferSource(uri.toString(), TransferKind.LOCAL)), mapOf(file.path to file.path))
            },
        ).also(DownloadPlanCodec::validate)
    }

    fun localZip(
        entry: CatalogEntry,
        uri: Uri,
        root: String,
    ): DownloadPlan {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        context.contentResolver.openInputStream(uri)!!.use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                size += n
                require(size <= 16L * 1024 * 1024 * 1024)
                digest.update(buffer, 0, n)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        return DownloadPlan(entry, listOf(DownloadArtifact("zip", size, hash, listOf(TransferSource(uri.toString(), TransferKind.LOCAL)), entry.manifest.files.associate { it.path to if (root.isBlank()) it.path else "${root.trimEnd('/')}/${it.path}" }, ArtifactFormat.ZIP))).also(DownloadPlanCodec::validate)
    }

    fun feeds(): List<Pair<String, String>> = prefs.getString("feeds", "[]")!!.let { raw -> JSONArray(raw).let { array -> (0 until array.length()).map { array.getJSONObject(it).let { it.getString("publisher") to it.getString("url") } } } }

    fun saveFeed(
        publisher: String,
        url: String,
        key: String,
    ) {
        require(publisher.startsWith("user."))
        ManifestValidation.identifier(publisher)
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null && uri.rawQuery == null && url.length <= 2048)
        val next = feeds().filterNot { it.first == publisher } + (publisher to url)
        set("feeds", JSONArray(next.map { JSONObject().put("publisher", it.first).put("url", it.second) }).toString())
        set("feed-key:$publisher", key.trim())
    }

    fun removeFeed(publisher: String) {
        synchronized(catalogGate) { if (registry.origins().any { it.id == publisher }) registry.removeUser(publisher) }
        set("feeds", JSONArray(feeds().filterNot { it.first == publisher }.map { JSONObject().put("publisher", it.first).put("url", it.second) }).toString())
        prefs.edit().remove("feed-key:$publisher").commit()
    }

    fun updateFeed(
        publisher: String,
        url: String,
    ) {
        val client =
            OkHttpClient
                .Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .build()
        try {
            fun fetch(
                address: String,
                max: Int,
            ): ByteArray {
                val request = Request.Builder().url(address)
                prefs.getString("credential:${origin(address)}", null)?.let { alias ->
                    val token = AndroidDownloadCredentials(context).token(alias, origin(address)) ?: throw DownloadException(DownloadError.AUTH_REQUIRED)
                    request.header("Authorization", "Bearer $token")
                }
                return client.newCall(request.build()).execute().use { reply ->
                    require(reply.code == 200) { "HTTP_${reply.code}" }
                    bounded(reply.body!!.byteStream(), max)
                }
            }
            val bytes = fetch(url, ManifestValidation.MAX_BYTES)
            val key = prefs.getString("feed-key:$publisher", "").orEmpty()
            if (key.isNotBlank()) {
                val publicKey =
                    java.security.KeyFactory
                        .getInstance("Ed25519")
                        .generatePublic(java.security.spec.X509EncodedKeySpec(android.util.Base64.decode(key, android.util.Base64.DEFAULT)))
                val signature = java.security.Signature.getInstance("Ed25519")
                signature.initVerify(publicKey)
                signature.update(bytes)
                require(signature.verify(android.util.Base64.decode(fetch("$url.sig", 4096), android.util.Base64.DEFAULT))) { "SIGNATURE_INVALID" }
            }
            synchronized(catalogGate) { registry.update(CatalogOrigin(publisher, publisher, SourceTrust.USER), bytes) }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    fun credential(
        scope: String,
        alias: String,
        token: String,
    ) {
        configurationUrl(scope)
        AndroidDownloadCredentials(context).set(alias, scope, token)
        set("credential:${origin(scope)}", alias)
    }

    fun origin(url: String): String {
        val uri = URI(url)
        return "${uri.scheme}://${uri.host.lowercase()}:${if (uri.port < 0) 443 else uri.port}"
    }

    private fun configurationUrl(value: String) {
        val uri = URI(value)
        require(value.length <= 2048 && uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null && uri.port in -1..65535 && uri.port != 0)
    }

    fun saveMirrors(
        original: String,
        candidates: String,
    ) {
        configurationUrl(original)
        val urls = candidates.lines().map(String::trim).filter(String::isNotEmpty)
        urls.forEach(::configurationUrl)
        require(urls.size <= 7)
        set("mirror:$original", urls.joinToString("\n"))
    }
}
