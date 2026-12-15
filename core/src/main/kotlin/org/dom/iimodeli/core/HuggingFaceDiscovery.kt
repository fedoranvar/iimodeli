package org.dom.iimodeli.core

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.Path
import java.security.MessageDigest

/** Official Hub API. Endpoint is an explicitly chosen HTTPS origin; tokens are scoped by the existing vault. */
class HuggingFaceDiscovery(
    cache: Path,
    endpoint: String = "https://huggingface.co",
    private val credentialRef: String? = null,
    credentials: DownloadCredentials = DownloadCredentials { _, _ -> null },
) : ModelDiscoveryProvider {
    override val id = "huggingface"
    val endpoint =
        endpoint.trimEnd('/').also {
            val uri = URI(it)
            validateTransferUri(uri, false)
            require(uri.path.orEmpty().isEmpty() && uri.query == null)
        }
    private val http = DiscoveryHttp(cache, this.endpoint, credentialRef, credentials)
    private val json = Json { ignoreUnknownKeys = true }
    private val tasks = mapOf("stt" to "automatic-speech-recognition", "tts" to "text-to-speech", "llm" to "text-generation", "vlm" to "image-text-to-text", "kws" to "keyword-spotting", "vad" to "voice-activity-detection", "embeddings" to "feature-extraction")

    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun repoPath(repo: String): String {
        require(Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,95}/[A-Za-z0-9_][A-Za-z0-9_.-]{0,95}").matches(repo))
        require(repo.split('/').none { it.endsWith('.') || it == ".." })
        return repo.split('/').joinToString("/") { encode(it) }
    }

    private fun commit(value: String): String = value.also { require(Regex("[a-f0-9]{40}").matches(it)) }

    private fun url(
        path: String,
        parameters: List<Pair<String, String>> = emptyList(),
    ): String = endpoint + path + if (parameters.isEmpty()) "" else parameters.joinToString("&", "?") { encode(it.first) + "=" + encode(it.second) }

    private fun element(reply: DiscoveryReply): JsonElement {
        JsonGuard(reply.body).check()
        return json.parseToJsonElement(reply.body)
    }

    private fun <T> page(
        reply: DiscoveryReply,
        values: List<T>,
    ) = DiscoveryPage(values, reply.next, reply.cached, reply.fetchedAt, reply.warning)

    private fun fetchPage(
        first: String,
        next: String?,
    ): DiscoveryReply {
        if (next != null) {
            http.validate(next)
            require(URI(next).rawPath == URI(first).rawPath)
        }
        return http.get(next ?: first)
    }

    override fun search(
        query: DiscoveryQuery,
        page: String?,
    ): DiscoveryPage<DiscoveredModel> {
        require(query.text.length <= 250 && query.limit in 1..50 && query.category in tasks.keys + "" && (query.minBytes ?: 0) >= 0 && (query.maxBytes ?: Long.MAX_VALUE) >= (query.minBytes ?: 0))
        val filters = listOfNotNull(tasks[query.category], query.language.takeIf { it.isNotBlank() }, query.format.lowercase().takeIf { it.isNotBlank() }, query.license.takeIf { it.isNotBlank() }?.let { "license:$it" })
        val fullText = query.search == DiscoverySearch.DESCRIPTION
        val parameters = mutableListOf("limit" to query.limit.toString())
        val first: String
        if (fullText) {
            require(query.text.isNotBlank())
            parameters += listOf("q" to query.text, "type" to "model")
            val skip = page?.toIntOrNull() ?: 0
            require(skip in 0..1000)
            parameters += "skip" to skip.toString()
            first = url("/api/search/full-text", parameters)
        } else {
            parameters +=
                listOf(
                    "full" to "true",
                    "cardData" to "true",
                    "sort" to
                        when (query.sort) {
                            DiscoverySort.DOWNLOADS -> "downloads"
                            DiscoverySort.POPULARITY -> "likes"
                            DiscoverySort.UPDATED -> "lastModified"
                        },
                    "direction" to "-1",
                )
            if (query.text.isNotBlank()) parameters += (if (query.search == DiscoverySearch.AUTHOR) "author" else "search") to query.text
            filters.forEach { parameters += "filter" to it }
            first = url("/api/models", parameters)
        }
        val reply = if (fullText) http.get(first) else fetchPage(first, page)
        val root = element(reply)
        var models =
            if (fullText) {
                root.jsonObject["hits"]!!.jsonArray.map { hit ->
                    val h = hit.jsonObject
                    val repo = h.string("name") ?: throw DiscoveryException("INVALID_REPLY")
                    val description =
                        h["formatted"]
                            ?.jsonObject
                            ?.get("fileContent")
                            ?.jsonArray
                            ?.joinToString("") { it.jsonObject.string("text").orEmpty() }
                            ?.take(4000)
                    // Enrich with authoritative model metadata, never fabricate download counts or licenses from search snippets.
                    repository(repo)
                        .items
                        .single()
                        .model
                        .copy(description = description)
                }
            } else {
                root.jsonArray.map { model(it.jsonObject) }
            }
        if (fullText) {
            models =
                models.filter { m ->
                    (query.category.isBlank() || m.category == query.category || tasks[query.category] in m.tags) &&
                        (query.language.isBlank() || query.language in m.languages) &&
                        (query.format.isBlank() || query.format in m.formats || query.format in m.tags) &&
                        (query.license.isBlank() || m.license == query.license)
                }
        }
        if (query.minBytes != null || query.maxBytes != null) models = models.map { m -> if (m.sizeBytes == null) repository(m.repo, m.revision ?: "main").items.single().model else m }.filter { it.sizeBytes != null && it.sizeBytes >= (query.minBytes ?: 0) && it.sizeBytes <= (query.maxBytes ?: Long.MAX_VALUE) }
        if (query.quantization.isNotBlank()) models = models.filter { m -> m.quantizations.any { it.equals(query.quantization, true) } }
        if (fullText) {
            models =
                when (query.sort) {
                    DiscoverySort.POPULARITY -> models.sortedByDescending { it.likes }
                    DiscoverySort.DOWNLOADS -> models.sortedByDescending { it.downloads }
                    DiscoverySort.UPDATED -> models.sortedByDescending { it.updated }
                }
        }
        val next =
            if (fullText) {
                val offset = (page?.toIntOrNull() ?: 0) + query.limit
                offset.takeIf { offset <= 1000 && offset < (root.jsonObject["estimatedTotalHits"]?.jsonPrimitive?.intOrNull ?: 0) }?.toString()
            } else {
                reply.next
            }
        return page(reply, models).copy(next = next)
    }

    private fun model(o: JsonObject): DiscoveredModel {
        val repo = o.string("id") ?: throw DiscoveryException("INVALID_REPLY")
        repoPath(repo)
        val tags = o["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val card = o["cardData"] as? JsonObject
        val paths = o["siblings"]?.jsonArray?.mapNotNull { it.jsonObject.string("rfilename") }.orEmpty()
        val languages =
            when (val language = card?.get("language")) {
                is JsonArray -> language.mapNotNull { it.jsonPrimitive.contentOrNull }
                is JsonPrimitive -> listOfNotNull(language.contentOrNull)
                else -> tags.filter { (Regex("[a-z]{2}").matches(it) || it in setOf("und", "mul", "zxx")) }
            }
        val sizes = o["siblings"]?.jsonArray?.map { it.jsonObject.number("size") }
        return DiscoveredModel(id, repo, o.string("author") ?: repo.substringBefore('/'), card?.string("description")?.take(4000), o.string("sha"), tasks.entries.firstOrNull { it.value == o.string("pipeline_tag") || it.value in tags }?.key, languages, tags, card?.string("license") ?: tags.firstOrNull { it.startsWith("license:") }?.substringAfter(':'), o.number("likes"), o.number("downloads"), o.string("lastModified"), sizes?.takeIf { it.isNotEmpty() && it.all { s -> s != null && s >= 0 } }?.sumOf { it!! }, (tags.filter { it in setOf("gguf", "onnx", "safetensors", "pytorch", "tflite") } + paths.mapNotNull(::format)).distinct(), paths.mapNotNull(::quantization).distinct())
    }

    override fun repository(
        repo: String,
        revision: String,
    ): DiscoveryPage<DiscoveryRepository> {
        require(revision.length in 1..200 && revision.none(Char::isISOControl))
        val reply = http.get(url("/api/models/${repoPath(repo)}/revision/${encode(revision)}", listOf("blobs" to "true")))
        val o = element(reply).jsonObject
        require(o.string("id") == repo)
        val model = model(o)
        val architectures =
            (o["config"] as? JsonObject)
                ?.get("architectures")
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
        return page(reply, listOf(DiscoveryRepository(model, commit(model.revision ?: throw DiscoveryException("NO_COMMIT")), architectures)))
    }

    override fun files(
        repo: String,
        commit: String,
        page: String?,
    ): DiscoveryPage<DiscoveryFile> {
        val first = url("/api/models/${repoPath(repo)}/tree/${commit(commit)}", listOf("recursive" to "true", "limit" to "100"))
        val reply = fetchPage(first, page)
        return page(
            reply,
            element(reply).jsonArray.filter { it.jsonObject.string("type") == "file" }.map {
                val o = it.jsonObject
                val path = o.string("path") ?: throw DiscoveryException("INVALID_REPLY")
                val lfs = o["lfs"] as? JsonObject
                DiscoveryFile(path, o.number("size"), (lfs?.string("oid") ?: lfs?.string("sha256"))?.takeIf { hash -> Regex("[a-f0-9]{64}").matches(hash) }, o.string("oid"), format(path), quantization(path))
            },
        )
    }

    override fun revisions(repo: String): DiscoveryPage<DiscoveryRevision> {
        val reply = http.get(url("/api/models/${repoPath(repo)}/refs"))
        val o = element(reply).jsonObject
        return page(reply, listOf("branches", "tags").flatMap { key -> o[key]?.jsonArray.orEmpty().map { DiscoveryRevision(it.jsonObject.string("name")!!, commit(it.jsonObject.string("targetCommit")!!)) } })
    }

    override fun readme(
        repo: String,
        commit: String,
    ): DiscoveryPage<String> {
        val reply = http.get(url("/${repoPath(repo)}/raw/${commit(commit)}/README.md"))
        return page(reply, listOf(reply.body))
    }

    override fun configuration(
        repo: String,
        commit: String,
        path: String,
    ): DiscoveryPage<String> {
        require(path in DiscoveryPackages.configurationPaths)
        val reply = http.get(url("/${repoPath(repo)}/raw/${commit(commit)}/$path"))
        JsonGuard(reply.body).check()
        require(json.parseToJsonElement(reply.body) is JsonObject)
        return page(reply, listOf(reply.body))
    }

    override fun importUrl(url: String): DiscoveryImport {
        val uri = URI(url)
        validateTransferUri(uri, false)
        require(origin(uri) in setOf(origin(URI(endpoint)), "https://huggingface.co:443"))
        require(uri.query == null && uri.fragment == null && uri.rawPath.length < 2048)
        val parts =
            uri.rawPath
                .trim('/')
                .split('/')
                .map { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
        require(parts.size >= 2)
        val repo = parts.take(2).joinToString("/")
        repoPath(repo)
        if (parts.size == 2) return DiscoveryImport(repo)
        require(parts.size >= 4 && parts[2] in setOf("tree", "blob", "resolve"))
        val file = if (parts[2] in setOf("blob", "resolve")) parts.drop(4).joinToString("/").also { ManifestValidation.path(it) } else null
        require(file != null || parts.size == 4)
        return DiscoveryImport(repo, parts[3], file)
    }

    override fun plan(
        repository: DiscoveryRepository,
        files: List<DiscoveryFile>,
        category: String,
    ): DownloadPlan {
        require(category in ManifestValidation.categories && files.size in 1..128 && files.map { it.path }.distinct().size == files.size)
        val repo = repository.model.repo
        val revision = commit(repository.commit)
        // Re-read the pinned tree: callers cannot inject arbitrary hashes/paths into the install mapping.
        val available = mutableListOf<DiscoveryFile>()
        var cursor: String? = null
        do {
            val page = this.files(repo, revision, cursor)
            available += page.items
            cursor = page.next
            require(available.size <= 10_000)
        } while (cursor != null && files.any { f -> available.none { it.path == f.path } })
        var smallBytes = 0L
        val selected =
            files.map { requested ->
                val file = available.single { it.path == requested.path }
                ManifestValidation.path(file.path)
                val size = file.size ?: throw DiscoveryException("SIZE_UNKNOWN")
                require(size > 0)
                val hash =
                    file.sha256 ?: run {
                        // Git object SHA-1 is not SHA-256. Hash only bounded ordinary Git files, checking the Git OID too.
                        require(size <= 4 * 1024 * 1024 && smallBytes + size <= 8 * 1024 * 1024) { "NO_TRUSTED_SHA256" }
                        smallBytes += size
                        val raw =
                            java.util.Base64
                                .getDecoder()
                                .decode(http.get(url("/${repoPath(repo)}/raw/$revision/${file.path.split('/').joinToString("/") { encode(it) }}"), binary = true).body)
                        require(raw.size.toLong() == size) { "SIZE_MISMATCH" }
                        val gitHash = MessageDigest.getInstance("SHA-1").digest("blob $size\u0000".toByteArray() + raw).joinToString("") { "%02x".format(it) }
                        require(file.gitOid == gitHash) { "GIT_HASH_MISMATCH" }
                        sha256(raw)
                    }
                file.copy(sha256 = hash)
            }
        val selection = sha256(selected.sortedBy { it.path }.joinToString("\n") { "${it.path}:${it.sha256}" }.toByteArray()).take(24)
        val key = ModelKey("user.huggingface", "repo-" + sha256(repo.toByteArray()).take(32), revision, "files-$selection")
        val sources = selected.mapIndexed { i, file -> ModelSource("f$i", endpoint + URI(DownloadSources.huggingFace(repo, revision, file.path).location).rawPath, revision, sizeBytes = file.size, sha256 = file.sha256) }
        val model = repository.model
        val manifest =
            ModelManifest(
                key = key,
                name = repo,
                description = "Hugging Face $repo; selected files; runtime compatibility unknown",
                category = category,
                family = "huggingface",
                versionOrder = 0,
                revision = revision,
                languages =
                    model.languages
                        .filter { Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*").matches(it) }
                        .distinct()
                        .take(64)
                        .ifEmpty { listOf("und") },
                license = ModelLicense(model.license?.takeIf { it.length <= 128 } ?: "unknown"),
                format =
                    selected
                        .mapNotNull { it.format }
                        .distinct()
                        .joinToString("-")
                        .lowercase()
                        .ifBlank { "unknown" }
                        .take(96),
                quantization =
                    selected
                        .mapNotNull { it.quantization }
                        .distinct()
                        .joinToString("-")
                        .lowercase()
                        .ifBlank { "unknown" }
                        .take(96),
                sources = sources,
                files = selected.mapIndexed { i, file -> ModelFile(file.path, file.size!!, file.sha256!!, "artifact", listOf("f$i")) },
                availability = Availability.INSTALLABLE,
                evidence = listOf("Untrusted Hub API metadata; pinned commit $revision; license ${model.license ?: "unknown"}; selection may be incomplete"),
            )
        return DownloadPlans.fromEntry(CatalogEntry(manifest, CatalogOrigin("user.huggingface", "user.huggingface", SourceTrust.USER)), sources.associate { it.url to credentialRef }.filterValues { it != null }.mapValues { it.value!! })
    }

    override fun close() = http.close()
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }

private fun format(path: String): String? = path.substringAfterLast('.', "").lowercase().takeIf { it in setOf("gguf", "onnx", "safetensors", "bin", "pt", "tflite") }

/** Explicit filename marker, not a claim about actual tensor precision. */
private fun quantization(path: String): String? =
    Regex("(?i)(?:^|[._/-])(Q[2-8](?:_[A-Z0-9]+)*|IQ[1-4](?:_[A-Z0-9]+)*|F16|F32|FP16|INT8|UINT8|BNB4)(?=[._/-]|$)")
        .find(path)
        ?.groupValues
        ?.get(1)
        ?.uppercase()
