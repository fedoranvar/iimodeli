package org.dom.iimodeli.core

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Locale

/** Codes are stable; messages/subjects must not be used for program control. */
enum class ErrorCode {
    INVALID_MANIFEST,
    SCHEMA_UNSUPPORTED,
    LIMIT_EXCEEDED,
    UNSAFE_PATH,
    DUPLICATE,
    TRUST_VIOLATION,
    ROLLBACK,
    CONFLICT,
    MISSING,
    SIZE_MISMATCH,
    HASH_MISMATCH,
    NO_SPACE,
    CANCELLED,
    STORAGE_IO,
    CORRUPT_METADATA,
    BUSY,
}

class CoreException(
    val code: ErrorCode,
    val subject: String = "",
    cause: Throwable? = null,
) : Exception("$code: $subject", cause)

internal fun demand(
    ok: Boolean,
    code: ErrorCode = ErrorCode.INVALID_MANIFEST,
    subject: String = "",
) {
    if (!ok) throw CoreException(code, subject)
}

@Serializable
data class ModelKey(
    val publisher: String,
    val modelId: String,
    val version: String,
    val variant: String,
)

/** Versions are opaque upstream labels. versionOrder explicitly orders releases within a model. */
@Serializable
data class ModelManifest(
    @Required val schemaVersion: Int = 1,
    val key: ModelKey,
    val name: String,
    val description: String,
    val category: String,
    val family: String,
    val versionOrder: Long,
    val revision: String,
    val languages: List<String>,
    val license: ModelLicense? = null,
    val format: String,
    val quantization: String,
    val runtimes: List<RuntimeRequirement> = emptyList(),
    val resources: Resources = Resources(),
    val sources: List<ModelSource> = emptyList(),
    val files: List<ModelFile> = emptyList(),
    /** Incomplete audited records can be browsed but never installed. */
    val availability: Availability = Availability.METADATA_ONLY,
    val evidence: List<String> = emptyList(),
) {
    val totalBytes: Long get() = files.sumOf { it.size }
}

@Serializable
enum class Availability { INSTALLABLE, METADATA_ONLY }

@Serializable
data class ModelLicense(
    val id: String,
    val url: String? = null,
    val acceptanceRequired: Boolean = false,
)

@Serializable
data class Resources(
    val minimumRamBytes: Long? = null,
    val provenance: String? = null,
)

@Serializable
data class ModelSource(
    val id: String,
    val url: String,
    val revision: String,
    /** Mirrors refer to the same source object, including archives. */
    val mirrors: List<String> = emptyList(),
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val archiveRoot: String? = null,
)

@Serializable
data class ModelFile(
    val path: String,
    val size: Long,
    val sha256: String,
    val role: String,
    val sourceIds: List<String> = emptyList(),
)

@Serializable
data class RuntimeRequirement(
    val runtimeId: String,
    val versions: List<String>,
    val adapterId: String,
    val modes: Set<StorageMode>,
    val evidence: String,
)

@Serializable
enum class StorageMode { STANDALONE, SHARED }

object ManifestValidation {
    const val MAX_BYTES = 2 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024 * 1024
    val categories = setOf("stt", "tts", "llm", "vlm", "kws", "vad", "embeddings")
    private val id = Regex("[a-z0-9][a-z0-9._-]{0,95}")
    private val digest = Regex("[a-f0-9]{64}")
    private val segment = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,95}")

    fun identifier(value: String) = demand(id.matches(value), subject = "identifier")

    fun hash(value: String) = demand(digest.matches(value), subject = "sha256")

    /** Portable relative paths only; no URI, encoded separator, dot or case aliases. */
    fun path(value: String) {
        val parts = value.split('/')
        demand(
            value.length <= 512 && parts.size in 1..16 &&
                parts.all {
                    segment.matches(it) && it != "." && it != ".." && !it.endsWith('.') &&
                        it.substringBefore('.').uppercase(Locale.ROOT) !in
                        setOf(
                            "CON",
                            "PRN",
                            "AUX",
                            "NUL",
                            "COM1",
                            "COM2",
                            "COM3",
                            "COM4",
                            "COM5",
                            "COM6",
                            "COM7",
                            "COM8",
                            "COM9",
                            "LPT1",
                            "LPT2",
                            "LPT3",
                            "LPT4",
                            "LPT5",
                            "LPT6",
                            "LPT7",
                            "LPT8",
                            "LPT9",
                        )
                },
            ErrorCode.UNSAFE_PATH,
            value.take(80),
        )
    }

    private fun text(
        value: String,
        max: Int = 4096,
    ) = demand(value.isNotBlank() && value.length <= max && value.none(Char::isISOControl), subject = "text")

    private fun url(value: String) {
        val uri =
            try {
                URI(value)
            } catch (_: Exception) {
                throw CoreException(ErrorCode.INVALID_MANIFEST, "url")
            }
        demand(
            uri.scheme == "https" && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null && value.length <= 2048,
            subject = "https url",
        )
    }

    fun validate(m: ModelManifest) {
        demand(m.schemaVersion == 1, ErrorCode.SCHEMA_UNSUPPORTED)
        listOf(m.key.publisher, m.key.modelId, m.key.variant, m.category, m.family, m.format, m.quantization).forEach(::identifier)
        // Version labels need not be SemVer (e.g. upstream date, GGUF variant, HF revision).
        text(m.key.version, 96)
        text(m.name, 256)
        text(m.description)
        text(m.revision, 256)
        demand(m.versionOrder >= 0)
        demand(m.languages.size in 1..64 && m.languages.distinct().size == m.languages.size)
        demand(m.languages.all { Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*").matches(it) }, subject = "languages")
        m.license?.let {
            text(it.id, 128)
            it.url?.let(::url)
        }
        m.resources.minimumRamBytes?.let {
            demand(it > 0 && !m.resources.provenance.isNullOrBlank(), subject = "resource provenance")
        }
        m.resources.provenance?.let { text(it) }
        demand(
            m.sources.size <= 256 && m.sources
                .map { it.id }
                .distinct()
                .size == m.sources.size,
            ErrorCode.DUPLICATE,
        )
        m.sources.forEach { s ->
            identifier(s.id)
            url(s.url)
            text(s.revision, 256)
            demand(s.mirrors.size <= 16, ErrorCode.LIMIT_EXCEEDED)
            s.mirrors.forEach(::url)
            s.sizeBytes?.let { demand(it in 1..MAX_TOTAL_BYTES, ErrorCode.LIMIT_EXCEEDED) }
            s.sha256?.let(::hash)
            s.archiveRoot?.let(::path)
        }
        demand(m.files.size <= 256, ErrorCode.LIMIT_EXCEEDED)
        val paths = m.files.map { it.path.lowercase(Locale.ROOT) }
        demand(paths.distinct().size == paths.size, ErrorCode.DUPLICATE, "paths")
        demand(paths.none { p -> paths.any { it.startsWith("$p/") } }, ErrorCode.UNSAFE_PATH, "file/directory collision")
        var total = 0L
        m.files.forEach { f ->
            path(f.path)
            hash(f.sha256)
            identifier(f.role)
            demand(f.size in 1..MAX_TOTAL_BYTES, ErrorCode.LIMIT_EXCEEDED)
            demand(f.size <= MAX_TOTAL_BYTES - total, ErrorCode.LIMIT_EXCEEDED)
            total += f.size
            demand(f.sourceIds.size <= 256 && f.sourceIds.distinct().size == f.sourceIds.size)
            demand(f.sourceIds.all { id -> m.sources.any { it.id == id } }, subject = "source reference")
        }
        demand(
            m.files
                .groupBy { it.sha256 }
                .values
                .all { fs -> fs.map { it.size }.distinct().size == 1 },
            subject = "digest sizes",
        )
        if (m.availability == Availability.INSTALLABLE) {
            demand(m.files.isNotEmpty() && m.license != null, subject = "incomplete package")
        }
        demand(m.runtimes.size <= 32 && m.evidence.size <= 32, ErrorCode.LIMIT_EXCEEDED)
        m.evidence.forEach { text(it) }
        m.runtimes.forEach { r ->
            identifier(r.runtimeId)
            identifier(r.adapterId)
            text(r.evidence)
            demand(r.versions.size in 1..32 && r.modes.isNotEmpty())
            r.versions.forEach { text(it, 96) }
        }
    }
}
