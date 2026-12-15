package org.dom.iimodeli.core

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import java.nio.file.Path
import java.util.Locale

@Serializable
data class CatalogManifest(
    @Required val schemaVersion: Int = 1,
    val publisher: String,
    val sequence: Long,
    val models: List<ModelManifest>,
)

object CatalogCodec {
    fun parse(bytes: ByteArray): CatalogManifest = Wire.decode<CatalogManifest>(bytes).also(::validate)

    fun encode(catalog: CatalogManifest): ByteArray {
        validate(catalog)
        return Wire.encode(catalog)
    }

    fun validate(c: CatalogManifest) {
        demand(c.schemaVersion == 1, ErrorCode.SCHEMA_UNSUPPORTED)
        ManifestValidation.identifier(c.publisher)
        demand(c.sequence >= 0 && c.models.size <= 1000, ErrorCode.LIMIT_EXCEEDED)
        demand(
            c.models
                .map { it.key }
                .distinct()
                .size == c.models.size,
            ErrorCode.DUPLICATE,
            "model versions",
        )
        c.models.forEach {
            ManifestValidation.validate(it)
            demand(it.key.publisher == c.publisher, ErrorCode.TRUST_VIOLATION, "publisher")
        }
    }
}

/** Trust is assigned by the caller, never read from a manifest. User feeds cannot shadow bundled IDs. */
@Serializable
enum class SourceTrust { BUNDLED, USER }

@Serializable
data class CatalogOrigin(
    val id: String,
    val publisher: String,
    val trust: SourceTrust,
)

@Serializable
internal data class CatalogSnapshot(
    val origin: CatalogOrigin,
    val catalog: CatalogManifest,
)

@Serializable
internal data class CatalogState(
    @Required val schemaVersion: Int = 1,
    val feeds: List<CatalogSnapshot> = emptyList(),
)

@Serializable
data class CatalogEntry(
    val manifest: ModelManifest,
    val origin: CatalogOrigin,
)

enum class CatalogSort { NAME, VERSION_DESC, SIZE_ASC }

data class ModelQuery(
    val text: String = "",
    val category: String? = null,
    val language: String? = null,
    val runtimeId: String? = null,
    val license: String? = null,
    val format: String? = null,
    val family: String? = null,
    val publisher: String? = null,
    val sort: CatalogSort = CatalogSort.NAME,
)

/** File cache updates are atomic and retain the last good feed on any validation failure. No network. */
class ModelRegistry(
    directory: Path,
) {
    private val disk = AtomicDirectory(directory)

    private fun state(): CatalogState {
        val bytes = disk.read("catalogs.json") ?: return CatalogState()
        return try {
            Wire.decode<CatalogState>(bytes).also { s ->
                demand(s.schemaVersion == 1, ErrorCode.SCHEMA_UNSUPPORTED)
                demand(
                    s.feeds
                        .map { it.origin.id }
                        .distinct()
                        .size == s.feeds.size,
                    ErrorCode.DUPLICATE,
                )
                s.feeds.forEach {
                    validateOrigin(it.origin, it.catalog)
                    CatalogCodec.validate(it.catalog)
                }
                demand(
                    s.feeds
                        .groupBy { it.catalog.publisher }
                        .values
                        .all { it.size == 1 },
                    ErrorCode.TRUST_VIOLATION,
                )
            }
        } catch (e: CoreException) {
            throw CoreException(ErrorCode.CORRUPT_METADATA, "catalogs", e)
        }
    }

    private fun validateOrigin(
        origin: CatalogOrigin,
        c: CatalogManifest,
    ) {
        ManifestValidation.identifier(origin.id)
        ManifestValidation.identifier(origin.publisher)
        demand(origin.publisher == c.publisher, ErrorCode.TRUST_VIOLATION, "origin publisher")
        demand((origin.trust == SourceTrust.USER) == origin.publisher.startsWith("user."), ErrorCode.TRUST_VIOLATION, "namespace")
    }

    fun update(
        origin: CatalogOrigin,
        bytes: ByteArray,
    ) = disk.locked {
        val incoming = CatalogCodec.parse(bytes)
        validateOrigin(origin, incoming)
        val old = state()
        val previous = old.feeds.find { it.origin.id == origin.id }
        if (previous != null) {
            demand(previous.origin == origin, ErrorCode.TRUST_VIOLATION, "origin changed")
            demand(incoming.sequence >= previous.catalog.sequence, ErrorCode.ROLLBACK)
            if (incoming.sequence == previous.catalog.sequence) {
                demand(incoming == previous.catalog, ErrorCode.CONFLICT, "sequence reused")
                return@locked
            }
        }
        demand(old.feeds.none { it.origin.id != origin.id && it.catalog.publisher == incoming.publisher }, ErrorCode.TRUST_VIOLATION)
        disk.write(
            "catalogs.json",
            Wire.encode(
                CatalogState(
                    feeds =
                        old.feeds.filterNot { it.origin.id == origin.id } +
                            CatalogSnapshot(origin, incoming),
                ),
            ),
        )
    }

    fun addBundled() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/catalog/bundled-v1.json")).use { it.readBytes() }
        update(CatalogOrigin("bundled", "org.dom", SourceTrust.BUNDLED), bytes)
    }

    fun removeUser(id: String) =
        disk.locked {
            val old = state()
            demand(
                old.feeds
                    .find { it.origin.id == id }
                    ?.origin
                    ?.trust == SourceTrust.USER,
                ErrorCode.TRUST_VIOLATION,
            )
            disk.write("catalogs.json", Wire.encode(old.copy(feeds = old.feeds.filterNot { it.origin.id == id })))
        }

    fun origins(): List<CatalogOrigin> = disk.locked { state().feeds.map { it.origin } }

    fun query(q: ModelQuery = ModelQuery()): List<CatalogEntry> =
        disk.locked {
            val text = q.text.lowercase(Locale.ROOT)
            val entries =
                state().feeds.flatMap { feed -> feed.catalog.models.map { CatalogEntry(it, feed.origin) } }.filter { entry ->
                    val m = entry.manifest
                    (
                        text.isEmpty() ||
                            listOf(m.name, m.description, m.key.modelId, m.family).any { it.lowercase(Locale.ROOT).contains(text) }
                    ) &&
                        (q.category == null || m.category == q.category) && (q.language == null || q.language in m.languages) &&
                        (q.runtimeId == null || m.runtimes.any { it.runtimeId == q.runtimeId }) &&
                        (q.license == null || m.license?.id == q.license) && (q.format == null || m.format == q.format) &&
                        (q.family == null || m.family == q.family) && (q.publisher == null || m.key.publisher == q.publisher)
                }
            val comparator =
                when (q.sort) {
                    CatalogSort.NAME -> compareBy<CatalogEntry> { it.manifest.name.lowercase(Locale.ROOT) }
                    CatalogSort.VERSION_DESC -> compareByDescending { it.manifest.versionOrder }
                    CatalogSort.SIZE_ASC -> compareBy { it.manifest.totalBytes }
                }
            entries.sortedWith(comparator.thenBy { it.manifest.key.toString() })
        }

    fun find(key: ModelKey): CatalogEntry? = query().find { it.manifest.key == key }

    fun versions(
        publisher: String,
        modelId: String,
    ): List<CatalogEntry> = query(ModelQuery(publisher = publisher, sort = CatalogSort.VERSION_DESC)).filter { it.manifest.key.modelId == modelId }
}

/** Client adapter is a capability declaration, not a loaded runtime or an inference service. */
data class RuntimeCapability(
    val runtimeId: String,
    val version: String,
    val adapterId: String,
    val modes: Set<StorageMode>,
)

sealed interface Compatibility {
    data class Eligible(
        val requirement: RuntimeRequirement,
    ) : Compatibility

    data object Unknown : Compatibility

    data class Incompatible(
        val reason: Reason,
    ) : Compatibility

    enum class Reason { RUNTIME, VERSION, ADAPTER, STORAGE_MODE }
}

object ModelCompatibility {
    fun check(
        model: ModelManifest,
        capability: RuntimeCapability,
        mode: StorageMode,
    ): Compatibility {
        ManifestValidation.validate(model)
        if (model.runtimes.isEmpty()) return Compatibility.Unknown
        val byRuntime = model.runtimes.filter { it.runtimeId == capability.runtimeId }
        if (byRuntime.isEmpty()) return Compatibility.Incompatible(Compatibility.Reason.RUNTIME)
        val byVersion = byRuntime.filter { capability.version in it.versions }
        if (byVersion.isEmpty()) return Compatibility.Incompatible(Compatibility.Reason.VERSION)
        val byAdapter = byVersion.filter { it.adapterId == capability.adapterId }
        if (byAdapter.isEmpty()) return Compatibility.Incompatible(Compatibility.Reason.ADAPTER)
        val supported =
            byAdapter.find { mode in it.modes && mode in capability.modes }
                ?: return Compatibility.Incompatible(Compatibility.Reason.STORAGE_MODE)
        return Compatibility.Eligible(supported)
    }
}
