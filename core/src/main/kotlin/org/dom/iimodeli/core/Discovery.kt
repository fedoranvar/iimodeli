package org.dom.iimodeli.core

import kotlinx.serialization.Serializable

/** Discovery metadata is untrusted and separate from signed Catalog/ModelRegistry. No runtime is loaded. */
interface ModelDiscoveryProvider : AutoCloseable {
    val id: String

    fun search(
        query: DiscoveryQuery,
        page: String? = null,
    ): DiscoveryPage<DiscoveredModel>

    fun repository(
        repo: String,
        revision: String = "main",
    ): DiscoveryPage<DiscoveryRepository>

    fun files(
        repo: String,
        commit: String,
        page: String? = null,
    ): DiscoveryPage<DiscoveryFile>

    fun revisions(repo: String): DiscoveryPage<DiscoveryRevision>

    fun readme(
        repo: String,
        commit: String,
    ): DiscoveryPage<String>

    /** Optional bounded JSON configuration reader for known packaging recipes. No code is evaluated. */
    fun configuration(
        repo: String,
        commit: String,
        path: String,
    ): DiscoveryPage<String> = throw DiscoveryException("CONFIGURATION_UNAVAILABLE")

    fun importUrl(url: String): DiscoveryImport

    fun plan(
        repository: DiscoveryRepository,
        files: List<DiscoveryFile>,
        category: String,
    ): DownloadPlan
}

@Serializable enum class DiscoverySearch { NAME, AUTHOR, DESCRIPTION }

@Serializable enum class DiscoverySort { POPULARITY, DOWNLOADS, UPDATED }

@Serializable data class DiscoveryQuery(
    val text: String = "",
    val search: DiscoverySearch = DiscoverySearch.NAME,
    val category: String = "",
    val language: String = "",
    val format: String = "",
    val quantization: String = "",
    val license: String = "",
    val minBytes: Long? = null,
    val maxBytes: Long? = null,
    val sort: DiscoverySort = DiscoverySort.DOWNLOADS,
    val limit: Int = 20,
)

/** Cached results carry their acquisition time and a visible stale/error marker. Tokens never enter this structure. */
data class DiscoveryPage<T>(
    val items: List<T>,
    val next: String? = null,
    val cached: Boolean = false,
    val fetchedAt: Long = 0,
    val warning: String? = null,
)

@Serializable data class DiscoveredModel(
    val provider: String,
    val repo: String,
    val author: String?,
    val description: String?,
    val revision: String?,
    val category: String?,
    val languages: List<String>,
    val tags: List<String>,
    val license: String?,
    val likes: Long?,
    val downloads: Long?,
    val updated: String?,
    val sizeBytes: Long? = null,
    val formats: List<String> = emptyList(),
    val quantizations: List<String> = emptyList(),
)

@Serializable data class DiscoveryRepository(
    val model: DiscoveredModel,
    val commit: String,
    val architectures: List<String> = emptyList(),
)

@Serializable data class DiscoveryFile(
    val path: String,
    val size: Long?,
    val sha256: String?,
    val gitOid: String?,
    val format: String?,
    val quantization: String?,
)

@Serializable data class DiscoveryRevision(
    val name: String,
    val commit: String,
)

data class DiscoveryImport(
    val repo: String,
    val revision: String = "main",
    val file: String? = null,
)

enum class DiscoveryCompatibility { VERIFIED, POTENTIAL, UNKNOWN, INCOMPATIBLE }

data class DiscoveryAssessment(
    val state: DiscoveryCompatibility,
    val evidence: String,
)

/** Supplied by the consuming runtime, never by Hub JSON. Exact verification must cover the selected file set. */
data class DiscoveryRuntime(
    val formats: Set<String>,
    val architectures: Set<String>,
    val evidence: String,
)

data class DiscoveryVerification(
    val repo: String,
    val commit: String,
    val hashes: Map<String, String>,
    val evidence: String,
)

object DiscoveryCompatibilityCheck {
    fun assess(
        repository: DiscoveryRepository,
        files: List<DiscoveryFile>,
        runtime: DiscoveryRuntime? = null,
        verification: DiscoveryVerification? = null,
    ): DiscoveryAssessment {
        if (verification != null && verification.evidence.isNotBlank() && verification.repo == repository.model.repo && verification.commit == repository.commit && files.isNotEmpty() && files.all { it.sha256 != null } && verification.hashes == files.associate { it.path to it.sha256!! }) {
            return DiscoveryAssessment(DiscoveryCompatibility.VERIFIED, verification.evidence)
        }
        if (runtime == null || files.isEmpty()) return DiscoveryAssessment(DiscoveryCompatibility.UNKNOWN, "No consumer runtime evidence")
        val weights = files.mapNotNull { it.format }.filter { it in setOf("gguf", "onnx", "safetensors", "bin", "pt", "tflite") }
        if (weights.isEmpty() || repository.architectures.isEmpty()) return DiscoveryAssessment(DiscoveryCompatibility.UNKNOWN, "Architecture or weights unknown")
        if (weights.none { it in runtime.formats } || repository.architectures.none { it in runtime.architectures }) return DiscoveryAssessment(DiscoveryCompatibility.INCOMPATIBLE, runtime.evidence)
        return DiscoveryAssessment(DiscoveryCompatibility.POTENTIAL, runtime.evidence)
    }
}

class DiscoveryException(
    val reason: String,
    val retryAfterSeconds: Long? = null,
) : Exception(reason)
