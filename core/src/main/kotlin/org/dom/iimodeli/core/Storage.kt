package org.dom.iimodeli.core

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

@Serializable
enum class InstalledState { VERIFIED_AT_IMPORT, }

@Serializable
data class InstalledModel(
    val manifest: ModelManifest,
    val manifestSha256: String,
    val origin: CatalogOrigin,
    val installedAt: String,
    val state: InstalledState = InstalledState.VERIFIED_AT_IMPORT,
)

@Serializable
internal data class StoreState(
    @Required val schemaVersion: Int = 1,
    val models: List<InstalledModel> = emptyList(),
)

data class SpaceUsage(
    val referencedBytes: Long,
    val uniqueBytes: Long,
    val orphanBytes: Long,
    val stagingBytes: Long,
)

data class StorageLimits(
    val quotaBytes: Long = ManifestValidation.MAX_TOTAL_BYTES,
    val safetyMarginBytes: Long = 16L * 1024 * 1024,
)

@Serializable
internal data class ExposureState(
    @Required val schemaVersion: Int = 1,
    @Required val blobs: Map<String, String> = emptyMap(),
)

data class CollectionResult(
    val deletedBytes: Long,
    val deletedBlobs: Int,
    val retainedExposedBytes: Long,
)

sealed interface Integrity {
    data object Valid : Integrity

    data class Invalid(
        val code: ErrorCode,
        val path: String,
    ) : Integrity
}

/** Implementations must provide read-only bytes; no URI-to-path conversion in Core. */
interface ModelReadHandle : AutoCloseable {
    val channel: SeekableByteChannel
}

/** Shared providers implement this at the IPC boundary; Standalone never requires a host. */
interface StorageProvider {
    val mode: StorageMode

    fun installed(): List<InstalledModel>

    fun verify(key: ModelKey): Integrity

    fun open(
        key: ModelKey,
        logicalPath: String,
    ): ModelReadHandle

    fun usage(): SpaceUsage
}

/** Marker for remote storage implementations; Core has no Android dependency. */
interface SharedStorageProvider : StorageProvider {
    override val mode: StorageMode get() = StorageMode.SHARED
}

/**
 * Synchronous, network-free CAS. Call off the UI thread. Only local streams, no archive extraction.
 * Blobs are never rewritten or automatically deleted, including after interrupted imports.
 */
class StandaloneStorageProvider(
    directory: Path,
    private val limits: StorageLimits = StorageLimits(),
    private val exposureEpoch: String? = null,
    private val usableBytes: () -> Long = { Files.getFileStore(directory).usableSpace },
) : StorageProvider {
    override val mode = StorageMode.STANDALONE
    private val disk = AtomicDirectory(directory)

    init {
        demand(exposureEpoch == null || exposureEpoch.length in 1..128)
        demand(limits.quotaBytes in 1..ManifestValidation.MAX_TOTAL_BYTES && limits.safetyMarginBytes >= 0)
        disk.locked {
            for (name in listOf("blobs", "staging")) {
                val path = disk.safe(name)
                Files.createDirectories(path)
                demand(Files.isDirectory(path, NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH)
            }
            disk.sync(disk.root)
            state()
            if (disk.read("exposure.json") == null) {
                // Legacy stores may have issued FDs before journaling existed; pin all existing bytes.
                val legacy = children("blobs").associate { it.fileName.toString() to (exposureEpoch ?: "unknown") }
                disk.write("exposure.json", Wire.encode(ExposureState(blobs = legacy)))
            }
            exposures()
            recoverUnlocked()
        }
    }

    private fun state(): StoreState {
        val bytes = disk.read("installed.json") ?: return StoreState()
        return try {
            Wire.decode<StoreState>(bytes).also { s ->
                demand(s.schemaVersion == 1, ErrorCode.SCHEMA_UNSUPPORTED)
                demand(
                    s.models
                        .map { it.manifest.key }
                        .distinct()
                        .size == s.models.size,
                    ErrorCode.DUPLICATE,
                )
                s.models.forEach {
                    ManifestValidation.validate(it.manifest)
                    validateOrigin(it.manifest, it.origin)
                    demand(it.manifest.availability == Availability.INSTALLABLE)
                    demand(sha256(ManifestCodec.encode(it.manifest)) == it.manifestSha256)
                    Instant.parse(it.installedAt)
                }
            }
        } catch (e: Exception) {
            if (e !is CoreException && e !is java.time.format.DateTimeParseException && e !is IllegalArgumentException) throw e
            throw CoreException(ErrorCode.CORRUPT_METADATA, "installed", e)
        }
    }

    private fun validateOrigin(
        m: ModelManifest,
        origin: CatalogOrigin,
    ) {
        ManifestValidation.identifier(origin.id)
        demand(
            origin.publisher == m.key.publisher &&
                (origin.trust == SourceTrust.USER) == origin.publisher.startsWith("user."),
            ErrorCode.TRUST_VIOLATION,
        )
    }

    override fun installed(): List<InstalledModel> = disk.locked { state().models }

    private fun find(key: ModelKey): InstalledModel =
        state().models.find { it.manifest.key == key }
            ?: throw CoreException(ErrorCode.MISSING, "model")

    /** Stream factories are invoked once for each unique blob. Caller owns provenance/trust selection. */
    fun importLocal(
        entry: CatalogEntry,
        files: Map<String, () -> InputStream>,
        cancelled: () -> Boolean = { false },
    ): InstalledModel =
        disk.locked {
            val m = ManifestCodec.parse(ManifestCodec.encode(entry.manifest)) // detach mutable caller collections
            validateOrigin(m, entry.origin)
            demand(m.availability == Availability.INSTALLABLE, subject = "metadata-only model")
            demand(files.keys == m.files.map { it.path }.toSet(), ErrorCode.MISSING, "exact file set required")
            val before = state()
            demand(before.models.none { it.manifest.key == m.key }, ErrorCode.CONFLICT, "already installed")
            recoverUnlocked()
            val unique = m.files.distinctBy { it.sha256 }
            val newBytes = unique.filterNot { Files.exists(disk.safe("blobs/${it.sha256}"), NOFOLLOW_LINKS) }.sumOf { it.size }
            val used = directoryBytes("blobs")
            demand(used <= limits.quotaBytes && newBytes <= limits.quotaBytes - used, ErrorCode.NO_SPACE, "quota")
            val free = usableBytes()
            demand(free >= limits.safetyMarginBytes && newBytes <= free - limits.safetyMarginBytes, ErrorCode.NO_SPACE, "free space")
            val staged = mutableListOf<Path>()

            fun active() {
                if (cancelled()) throw CoreException(ErrorCode.CANCELLED)
            }
            try {
                for (f in unique) {
                    active()
                    val target = disk.safe("blobs/${f.sha256}")
                    if (Files.exists(target, NOFOLLOW_LINKS)) {
                        checkFile(target, f, ::active)
                        continue
                    }
                    val part = disk.safe("staging/${UUID.randomUUID()}.part")
                    staged.add(part)
                    FileChannel.open(part, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { output ->
                        files.getValue(f.path).invoke().use { input ->
                            copyVerified(input, output, f, ::active)
                        }
                        output.force(true)
                    }
                    // No existing blob may be truncated/replaced. All writers serialize through store.lock.
                    demand(!Files.exists(target, NOFOLLOW_LINKS), ErrorCode.CONFLICT, "blob appeared")
                    Files.move(part, target, ATOMIC_MOVE)
                    disk.sync(disk.safe("blobs"))
                }
                active()
                val result = InstalledModel(m, sha256(ManifestCodec.encode(m)), entry.origin, Instant.now().toString())
                disk.write("installed.json", Wire.encode(StoreState(models = before.models + result)))
                result
            } finally {
                staged.forEach { Files.deleteIfExists(it) }
            }
        }

    override fun verify(key: ModelKey): Integrity =
        disk.locked {
            val model = find(key)
            for (f in model.manifest.files) {
                try {
                    checkFile(disk.safe("blobs/${f.sha256}"), f)
                } catch (e: CoreException) {
                    if (e.code !in setOf(ErrorCode.MISSING, ErrorCode.SIZE_MISMATCH, ErrorCode.HASH_MISMATCH)) throw e
                    return@locked Integrity.Invalid(e.code, f.path)
                }
            }
            Integrity.Valid
        }

    override fun open(
        key: ModelKey,
        logicalPath: String,
    ): ModelReadHandle =
        disk.locked {
            ManifestValidation.path(logicalPath)
            val f = find(key).manifest.files.find { it.path == logicalPath } ?: throw CoreException(ErrorCode.MISSING, "file")
            val path = disk.safe("blobs/${f.sha256}")
            // Verify on acquisition: no cached integrity assumption after external corruption.
            checkFile(path, f)
            expose(f.sha256)
            val opened = FileChannel.open(path, READ, NOFOLLOW_LINKS)
            object : ModelReadHandle {
                override val channel: SeekableByteChannel = opened

                override fun close() {
                    opened.close()
                }
            }
        }

    /** Owner-side platform bridge. Open read-only in the callback under the CAS lock.
     * Never send this private path over IPC.
     */
    fun <T> withVerifiedFile(
        key: ModelKey,
        logicalPath: String,
        openReadOnly: (Path) -> T,
    ): T =
        disk.locked {
            ManifestValidation.path(logicalPath)
            val file =
                find(key).manifest.files.find { it.path == logicalPath }
                    ?: throw CoreException(ErrorCode.MISSING, "file")
            val path = disk.safe("blobs/${file.sha256}")
            checkFile(path, file)
            expose(file.sha256)
            openReadOnly(path)
        }

    /** Removes only a metadata reference. Bytes remain immutable; no unsafe GC or lifetime promises. */
    fun forget(key: ModelKey) =
        disk.locked {
            val old = state()
            demand(old.models.any { it.manifest.key == key }, ErrorCode.MISSING)
            disk.write("installed.json", Wire.encode(StoreState(models = old.models.filterNot { it.manifest.key == key })))
        }

    /** Checks a published CAS object without issuing bytes or an FD. Used to avoid repeat downloads. */
    fun hasVerifiedBlob(
        file: ModelFile,
        cancelled: () -> Unit = {},
    ): Boolean =
        disk.locked {
            ManifestValidation.hash(file.sha256)
            demand(file.size in 1..ManifestValidation.MAX_TOTAL_BYTES)
            val path = disk.safe("blobs/${file.sha256}")
            if (!Files.exists(path, NOFOLLOW_LINKS)) return@locked false
            checkFile(path, file, cancelled)
            true
        }

    private fun exposures(): ExposureState =
        try {
            val result = Wire.decode<ExposureState>(disk.read("exposure.json") ?: throw CoreException(ErrorCode.CORRUPT_METADATA))
            demand(result.schemaVersion == 1 && result.blobs.size <= 8192)
            result.blobs.forEach { (hash, epoch) ->
                ManifestValidation.hash(hash)
                demand(epoch.length in 1..128)
            }
            result
        } catch (e: Exception) {
            throw CoreException(ErrorCode.CORRUPT_METADATA, "exposure journal", e)
        }

    private fun expose(hash: String) {
        val before = exposures()
        val epoch = exposureEpoch ?: "unknown"
        demand(epoch.length in 1..128)
        if (before.blobs[hash] != epoch) {
            val next = before.copy(blobs = before.blobs + (hash to epoch))
            demand(next.blobs.size <= 8192, ErrorCode.LIMIT_EXCEEDED)
            disk.write("exposure.json", Wire.encode(next)) // durable before descriptor/channel can escape
        }
    }

    /** Explicit conservative GC. Caller supplies a trusted boot epoch, never a timestamp/JSON claim.
     * Same-epoch/unknown exposures survive close/revoke/forget: arbitrary mmap/dup is not observable.
     */
    fun collectUnused(protectedDigests: Set<String> = emptySet()): CollectionResult =
        disk.locked {
            val referenced =
                state()
                    .models
                    .flatMap { it.manifest.files }
                    .map { it.sha256 }
                    .toSet() + protectedDigests
            protectedDigests.forEach(ManifestValidation::hash)
            val exposed = exposures().blobs
            var deleted = 0L
            var count = 0
            var retained = 0L
            for (path in children("blobs")) {
                val hash = path.fileName.toString()
                if (hash in referenced) continue
                val epoch = exposed[hash]
                if (epoch != null && (epoch == "unknown" || exposureEpoch == null || epoch == exposureEpoch)) {
                    retained += Files.size(path)
                    continue
                }
                val size = Files.size(path)
                Files.delete(path) // unlink only; never truncate or overwrite an inode
                disk.sync(disk.safe("blobs"))
                deleted += size
                count++
            }
            val remaining = exposed.filterKeys { Files.exists(disk.safe("blobs/$it"), NOFOLLOW_LINKS) }
            if (remaining != exposed) disk.write("exposure.json", Wire.encode(ExposureState(blobs = remaining)))
            CollectionResult(deleted, count, retained)
        }

    override fun usage(): SpaceUsage =
        disk.locked {
            val models = state().models
            val refs = models.flatMap { it.manifest.files }
            val digests = refs.map { it.sha256 }.toSet()
            val uniqueBytes = children("blobs").filter { it.fileName.toString() in digests }.sumOf { Files.size(it) }
            SpaceUsage(refs.sumOf { it.size }, uniqueBytes, directoryBytes("blobs") - uniqueBytes, directoryBytes("staging"))
        }

    fun recover() =
        disk.locked {
            state()
            recoverUnlocked()
        }

    private fun recoverUnlocked() {
        // Only our regular staging files are disposable; never recurse into arbitrary directories/links.
        val parts = children("staging")
        demand(parts.all { Regex("[a-f0-9-]{36}\\.part").matches(it.fileName.toString()) }, ErrorCode.UNSAFE_PATH, "unknown staging file")
        parts.forEach { Files.delete(it) }
        disk.sync(disk.safe("staging"))
        // .pending is never a committed state. Its removal cannot discard installed metadata.
        listOf("installed.json.pending").forEach { Files.deleteIfExists(disk.safe(it)) }
    }

    private fun children(name: String): List<Path> =
        Files.list(disk.safe(name)).use { stream ->
            stream.iterator().asSequence().toList().onEach { p ->
                demand(!Files.isSymbolicLink(p) && Files.isRegularFile(p, NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH, "store entry")
                if (name == "blobs") ManifestValidation.hash(p.fileName.toString())
            }
        }

    private fun directoryBytes(name: String): Long =
        children(name).fold(0L) { total, p ->
            val size = Files.size(p)
            demand(size <= Long.MAX_VALUE - total, ErrorCode.LIMIT_EXCEEDED)
            total + size
        }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

private fun checkFile(
    path: Path,
    expected: ModelFile,
    active: () -> Unit = {},
) {
    demand(Files.exists(path, NOFOLLOW_LINKS), ErrorCode.MISSING, expected.path)
    demand(Files.isRegularFile(path, NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH, expected.path)
    demand(Files.size(path) == expected.size, ErrorCode.SIZE_MISMATCH, expected.path)
    Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { copyVerified(it, null, expected, active) }
}

private fun copyVerified(
    input: InputStream,
    output: FileChannel?,
    expected: ModelFile,
    active: () -> Unit,
) {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        active()
        // At most one extra byte is read beyond the declared length, even from an unbounded stream.
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), expected.size - size + 1).toInt())
        if (n < 0) break
        demand(n > 0, ErrorCode.STORAGE_IO, "non-progressing stream")
        size += n
        demand(size <= expected.size, ErrorCode.SIZE_MISMATCH, expected.path)
        digest.update(buffer, 0, n)
        if (output != null) {
            val bytes = ByteBuffer.wrap(buffer, 0, n)
            while (bytes.hasRemaining()) {
                active()
                output.write(bytes)
            }
        }
    }
    demand(size == expected.size, ErrorCode.SIZE_MISMATCH, expected.path)
    demand(digest.digest().hex() == expected.sha256, ErrorCode.HASH_MISMATCH, expected.path)
}
