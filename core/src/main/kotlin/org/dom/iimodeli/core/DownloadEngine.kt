package org.dom.iimodeli.core

import kotlinx.serialization.Serializable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

@Serializable
enum class DownloadStatus { QUEUED, RUNNING, INSTALLING, RETRY_WAIT, PAUSED, CANCELLING, CANCELLED, SUCCEEDED, FAILED }

@Serializable
internal enum class DownloadIntent { RUN, PAUSE, CANCEL }

@Serializable
internal data class ArtifactProgress(
    val bytes: Long = 0,
    val etag: String? = null,
    val modified: String? = null,
    val source: Int = 0,
    val failures: Int = 0,
)

@Serializable
internal data class QueueJob(
    val id: String,
    val plan: DownloadPlan,
    val owner: String?,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val intent: DownloadIntent = DownloadIntent.RUN,
    val artifacts: List<ArtifactProgress> = plan.artifacts.map { ArtifactProgress() },
    val attempts: Int = 0,
    val retryAt: Long = 0,
    val error: DownloadError? = null,
    val phase: String = "QUEUED",
)

@Serializable
internal data class DownloadQueue(
    @kotlinx.serialization.Required val schemaVersion: Int = 1,
    @kotlinx.serialization.Required val jobs: List<QueueJob> = emptyList(),
    val parallelism: Int = 2,
)

data class DownloadPolicy(
    val parallelism: Int = 2,
    val maxAttempts: Int = 5,
    val retryBaseMillis: Long = 1000,
    val retryMaxMillis: Long = 60000,
    val connectTimeoutMillis: Int = 15000,
    val readTimeoutMillis: Int = 15000,
    val maxTemporaryBytes: Long = 16L * 1024 * 1024 * 1024,
    val safetyMarginBytes: Long = 16L * 1024 * 1024,
    val allowLoopbackHttp: Boolean = false,
    val maxArchiveRatio: Int = 200,
    val maxArchiveEntries: Int = 2048,
)

@Serializable
data class DownloadSnapshot(
    val id: String,
    val key: ModelKey,
    val name: String,
    val owner: String?,
    val status: DownloadStatus,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBytesPerSecond: Long,
    val etaSeconds: Long?,
    val attempts: Int,
    val retryAtMillis: Long,
    val error: DownloadError?,
    val phase: String,
)

object DownloadSnapshotsCodec {
    fun encode(snapshots: List<DownloadSnapshot>): ByteArray = Wire.encode(snapshots)

    fun parse(bytes: ByteArray): List<DownloadSnapshot> = Wire.decode(bytes)
}

/** Platform-neutral persistent engine. All mutation APIs are synchronous IO; callbacks never carry secrets.
 * One OS lock owns a queue across instances/processes. Each model commits through the existing CAS installer.
 */
class DownloadEngine(
    directory: Path,
    private val storage: StandaloneStorageProvider,
    private val policy: DownloadPolicy = DownloadPolicy(),
    credentials: DownloadCredentials = DownloadCredentials { _, _ -> null },
    private val localFiles: DownloadLocalFiles = pathLocalFiles,
    private val usableBytes: () -> Long = { Files.getFileStore(directory).usableSpace },
    private val installer: (CatalogEntry, Map<String, () -> InputStream>, () -> Boolean) -> InstalledModel = { entry, files, cancelled -> storage.importLocal(entry, files, cancelled) },
    private val networkAllowed: () -> Boolean = { true },
) : AutoCloseable {
    private val disk = AtomicDirectory(directory)
    private val mutex = Any()
    private val installMutex = Any()
    private val ownership: FileChannel = FileChannel.open(disk.safe("queue.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
    private val ownerLock: FileLock
    private var queue: DownloadQueue
    private var healthy = true
    private var running = false

    @Volatile var isClosed: Boolean = false
        private set
    private val active = mutableSetOf<String>()
    private val connections = mutableMapOf<String, () -> Unit>()
    private val reservations = mutableMapOf<String, Long>()
    private val rates = mutableMapOf<String, Pair<Long, Long>>()
    private var concurrency = policy.parallelism
    private val httpDelegate = lazy { DownloadHttp(policy, credentials) }
    private val http by httpDelegate
    private val workers = Executors.newFixedThreadPool(8) { task -> Thread(task, "iimodeli-download").apply { isDaemon = true } }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "iimodeli-queue").apply { isDaemon = true } }

    init {
        try {
            ownerLock = ownership.tryLock() ?: throw CoreException(ErrorCode.BUSY, "download queue")
        } catch (e: Exception) {
            ownership.close()
            throw CoreException(ErrorCode.BUSY, "download queue", e)
        }
        try {
            demand(policy.parallelism in 1..8 && policy.maxAttempts in 1..20 && policy.retryBaseMillis >= 1 && policy.retryMaxMillis >= policy.retryBaseMillis)
            demand(policy.maxTemporaryBytes in 1..ManifestValidation.MAX_TOTAL_BYTES && policy.safetyMarginBytes >= 0)
            demand(policy.connectTimeoutMillis in 1..60000 && policy.readTimeoutMillis in 1..60000 && policy.maxArchiveRatio in 1..10000 && policy.maxArchiveEntries in 1..2048)
            for (name in listOf("parts", "unpack")) {
                Files.createDirectories(disk.safe(name))
                demand(Files.isDirectory(disk.safe(name), NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH)
            }
            disk.sync(disk.root)
            queue = disk.read("queue.json")?.let { bytes ->
                try {
                    Wire.decode<DownloadQueue>(bytes).also(::validateQueue)
                } catch (e: Exception) {
                    throw CoreException(ErrorCode.CORRUPT_METADATA, "download queue", e)
                }
            } ?: DownloadQueue(parallelism = policy.parallelism)
            concurrency = queue.parallelism
            queue =
                queue.copy(
                    jobs =
                        queue.jobs.map { job ->
                            when {
                                job.intent == DownloadIntent.CANCEL -> job.copy(status = DownloadStatus.CANCELLED)
                                job.intent == DownloadIntent.PAUSE -> job.copy(status = DownloadStatus.PAUSED)
                                job.status in setOf(DownloadStatus.RUNNING, DownloadStatus.INSTALLING) -> job.copy(status = DownloadStatus.QUEUED)
                                else -> job
                            }
                        },
                )
            persist(queue)
            Files.deleteIfExists(disk.safe("queue.json.pending"))
            queue.jobs.filter { it.status in setOf(DownloadStatus.CANCELLED, DownloadStatus.SUCCEEDED) }.forEach { cleanup(it) }
            scheduler.scheduleWithFixedDelay({
                try {
                    dispatch()
                } catch (_: Exception) {
                    synchronized(mutex) {
                        healthy = false
                        running = false
                    }
                }
            }, 0, 100, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            ownerLock.release()
            ownership.close()
            workers.shutdownNow()
            scheduler.shutdownNow()
            throw e
        }
    }

    private fun validateQueue(value: DownloadQueue) {
        demand(
            value.parallelism in 1..8 && value.schemaVersion == 1 && value.jobs.size <= 32 && value.jobs
                .map { it.id }
                .distinct()
                .size == value.jobs.size,
        )
        value.jobs.forEach { job ->
            demand(UUID.fromString(job.id).toString() == job.id && job.owner.orEmpty().length <= 128)
            DownloadPlanCodec.validate(job.plan)
            demand(job.artifacts.size == job.plan.artifacts.size && job.attempts in 0..100 && job.retryAt >= 0)
            job.artifacts.zip(job.plan.artifacts).forEach { (progress, artifact) ->
                demand(progress.bytes in 0..artifact.size && progress.source in artifact.sources.indices && progress.failures in 0..100)
                demand(progress.etag.orEmpty().length <= 2048 && progress.modified.orEmpty().length <= 2048)
            }
        }
    }

    private fun persist(value: DownloadQueue) {
        val bytes = Wire.encode(value)
        Wire.decode<DownloadQueue>(bytes).also(::validateQueue) // invalid requests do not poison a healthy queue
        try {
            disk.write("queue.json", bytes)
            queue = value
        } catch (e: Exception) {
            healthy = false
            running = false
            throw e
        }
    }

    private fun checkHealthy() {
        check(!isClosed)
        if (!healthy) throw CoreException(ErrorCode.CORRUPT_METADATA, "download queue")
    }

    private fun job(id: String): QueueJob = queue.jobs.find { it.id == id } ?: throw CoreException(ErrorCode.MISSING, "download")

    private fun change(
        id: String,
        transform: (QueueJob) -> QueueJob,
    ) = synchronized(mutex) {
        checkHealthy()
        persist(queue.copy(jobs = queue.jobs.map { if (it.id == id) transform(it) else it }))
    }

    fun enqueue(
        plan: DownloadPlan,
        owner: String? = null,
    ): String =
        synchronized(mutex) {
            checkHealthy()
            val detached = DownloadPlanCodec.parse(DownloadPlanCodec.encode(plan))
            demand(queue.jobs.size < 32 && owner.orEmpty().length <= 128, ErrorCode.LIMIT_EXCEEDED)
            val id = UUID.randomUUID().toString()
            persist(queue.copy(jobs = queue.jobs + QueueJob(id, detached, owner)))
            id
        }

    fun start() =
        synchronized(mutex) {
            checkHealthy()
            running = true
        }

    /** Stop transfers but preserve intent/partials; a new start/process resumes RUN jobs. */
    fun stop() {
        val sockets =
            synchronized(mutex) {
                running = false
                connections.values.toList()
            }
        sockets.forEach { it.invoke() }
    }

    fun setParallelism(value: Int) =
        synchronized(mutex) {
            checkHealthy()
            demand(value in 1..8)
            persist(queue.copy(parallelism = value))
            concurrency = value
        }

    fun pause(id: String) = control(id, DownloadIntent.PAUSE)

    fun cancel(id: String) = control(id, DownloadIntent.CANCEL)

    private fun control(
        id: String,
        intent: DownloadIntent,
    ) {
        val socket =
            synchronized(mutex) {
                checkHealthy()
                val before = job(id)
                if (before.status in setOf(DownloadStatus.SUCCEEDED, DownloadStatus.CANCELLED)) return
                val status =
                    if (id in active) {
                        if (intent == DownloadIntent.CANCEL) DownloadStatus.CANCELLING else before.status
                    } else if (intent == DownloadIntent.CANCEL) {
                        DownloadStatus.CANCELLED
                    } else {
                        DownloadStatus.PAUSED
                    }
                change(id) { it.copy(intent = intent, status = status) }
                if (id !in active && intent == DownloadIntent.CANCEL) cleanup(job(id))
                connections[id]
            }
        socket?.invoke()
    }

    fun resume(id: String) =
        synchronized(mutex) {
            checkHealthy()
            val before = job(id)
            demand(id !in active && before.status !in setOf(DownloadStatus.CANCELLED, DownloadStatus.SUCCEEDED), ErrorCode.BUSY)
            change(id) { it.copy(intent = DownloadIntent.RUN, status = DownloadStatus.QUEUED, attempts = 0, retryAt = 0, error = null) }
        }

    fun pauseAll() {
        snapshots().filter { it.status !in setOf(DownloadStatus.CANCELLED, DownloadStatus.SUCCEEDED, DownloadStatus.FAILED) }.forEach { pause(it.id) }
    }

    fun prune(id: String) =
        synchronized(mutex) {
            checkHealthy()
            val before = job(id)
            demand(id !in active && before.status in setOf(DownloadStatus.CANCELLED, DownloadStatus.SUCCEEDED, DownloadStatus.FAILED), ErrorCode.BUSY)
            cleanup(before)
            persist(queue.copy(jobs = queue.jobs.filterNot { it.id == id }))
        }

    fun snapshots(): List<DownloadSnapshot> =
        synchronized(mutex) {
            checkHealthy()
            queue.jobs.map { job ->
                val done = if (job.status == DownloadStatus.SUCCEEDED) job.plan.artifacts.sumOf { it.size } else job.artifacts.sumOf { it.bytes }
                val total = job.plan.artifacts.sumOf { it.size }
                val rate = (if (job.status == DownloadStatus.RUNNING && job.id in active) rates[job.id] else null)?.let { (bytes, start) -> (bytes * 1_000_000_000.0 / maxOf(1, System.nanoTime() - start)).toLong() } ?: 0
                DownloadSnapshot(
                    job.id,
                    job.plan.entry.manifest.key,
                    job.plan.entry.manifest.name,
                    job.owner,
                    job.status,
                    done,
                    total,
                    rate,
                    if (rate > 0) (total - done).coerceAtLeast(0) / rate else null,
                    job.attempts,
                    job.retryAt,
                    job.error,
                    job.phase,
                )
            }
        }

    fun hasRunnableJobs(): Boolean = snapshots().any { it.status in setOf(DownloadStatus.QUEUED, DownloadStatus.RUNNING, DownloadStatus.INSTALLING, DownloadStatus.RETRY_WAIT, DownloadStatus.CANCELLING) }

    private fun dispatch() {
        synchronized(mutex) {
            if (!running || !healthy || isClosed) return
            val ready = queue.jobs.filter { it.id !in active && it.intent == DownloadIntent.RUN && it.status in setOf(DownloadStatus.QUEUED, DownloadStatus.RETRY_WAIT) && it.retryAt <= System.currentTimeMillis() }
            val claimed =
                active
                    .flatMap {
                        job(it)
                            .plan.entry.manifest.files
                            .map { file -> file.sha256 }
                    }.toMutableSet()
            for (next in ready) {
                if (next.plan.artifacts.any { artifact -> artifact.sources.any { it.kind == TransferKind.HTTPS } } && !networkAllowed()) continue
                if (active.size >= concurrency) break
                val digests =
                    next.plan.entry.manifest.files
                        .map { it.sha256 }
                if (digests.any { it in claimed }) continue // wait for CAS publication instead of fetching duplicate weights
                claimed.addAll(digests)
                active += next.id
                rates[next.id] = 0L to System.nanoTime()
                change(next.id) { it.copy(status = DownloadStatus.RUNNING, attempts = it.attempts + 1, error = null, phase = "DOWNLOAD") }
                workers.execute { execute(next.id) }
            }
        }
    }

    private class InterruptedTransfer : RuntimeException()

    private fun ongoing(id: String) {
        synchronized(mutex) {
            if (!running || !healthy || isClosed || job(id).intent != DownloadIntent.RUN) throw InterruptedTransfer()
            if (job(id).plan.artifacts.any { artifact -> artifact.sources.any { it.kind == TransferKind.HTTPS } } && !networkAllowed()) throw InterruptedTransfer()
        }
    }

    private fun part(
        job: QueueJob,
        artifact: DownloadArtifact,
    ): Path = disk.safe("parts/${job.id}.${artifact.id}.part")

    private fun unpacked(
        job: QueueJob,
        file: ModelFile,
    ): Path =
        disk.safe(
            "unpack/j${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                ByteBuffer
                    .allocate(16)
                    .putLong(UUID.fromString(job.id).mostSignificantBits)
                    .putLong(UUID.fromString(job.id).leastSignificantBits)
                    .array(),
            )}.${file.sha256}.blob",
        )

    private fun temporaryUsage(): Long =
        listOf("parts", "unpack").sumOf { name ->
            Files.list(disk.safe(name)).use { paths ->
                paths.iterator().asSequence().sumOf { path ->
                    demand(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path), ErrorCode.UNSAFE_PATH)
                    Files.size(path)
                }
            }
        }

    private fun ownUsage(job: QueueJob): Long =
        (
            job.plan.artifacts.map { part(job, it) } +
                job.plan.entry.manifest.files
                    .map { unpacked(job, it) }
        ).distinct().sumOf { if (Files.exists(it, NOFOLLOW_LINKS)) Files.size(it) else 0 }

    private fun reserve(
        id: String,
        peak: Long,
    ) = synchronized(mutex) {
        val current = job(id)
        val own = ownUsage(current)
        val otherRemaining = reservations.filterKeys { it != id }.entries.sumOf { (key, bytes) -> (bytes - ownUsage(job(key))).coerceAtLeast(0) }
        val remaining = (peak - own).coerceAtLeast(0)
        val usage = temporaryUsage()
        if (usage + otherRemaining + remaining > policy.maxTemporaryBytes || usableBytes() < policy.safetyMarginBytes + otherRemaining + remaining) throw DownloadException(DownloadError.NO_SPACE)
        reservations[id] = peak
    }

    private fun cleanup(job: QueueJob) {
        val paths =
            (
                job.plan.artifacts.map { part(job, it) } +
                    job.plan.entry.manifest.files
                        .map { unpacked(job, it) }
            ).distinct()
        for (path in paths) {
            if (Files.exists(path, NOFOLLOW_LINKS)) {
                demand(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path), ErrorCode.UNSAFE_PATH)
                Files.delete(path)
            }
        }
        disk.sync(disk.safe("parts"))
        disk.sync(disk.safe("unpack"))
    }

    private fun progress(
        id: String,
        index: Int,
        transform: (ArtifactProgress) -> ArtifactProgress,
    ) = change(id) { before -> before.copy(artifacts = before.artifacts.mapIndexed { i, p -> if (i == index) transform(p) else p }) }

    private fun verified(
        path: Path,
        size: Long,
        expected: String,
        cancelled: () -> Unit,
    ): Boolean {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return false
        demand(Files.isRegularFile(path, NOFOLLOW_LINKS) && !Files.isSymbolicLink(path), ErrorCode.UNSAFE_PATH)
        if (Files.size(path) != size) return false
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, READ, NOFOLLOW_LINKS).use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                cancelled()
                val n = input.read(bytes)
                if (n < 0) break
                if (n == 0) throw IOException("non-progressing stream")
                hash.update(bytes, 0, n)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) } == expected
    }

    private fun reset(
        id: String,
        index: Int,
        path: Path,
    ) {
        if (Files.exists(path, NOFOLLOW_LINKS)) {
            demand(Files.isRegularFile(path, NOFOLLOW_LINKS), ErrorCode.UNSAFE_PATH)
            Files.delete(path)
            disk.sync(path.parent)
        }
        progress(id, index) { it.copy(bytes = 0, etag = null, modified = null) }
    }

    private fun execute(id: String) {
        var index = -1
        try {
            val current = synchronized(mutex) { job(id) }
            val model = current.plan.entry.manifest
            val installed = storage.installed().find { it.manifest.key == model.key }
            if (installed != null) {
                if (installed.manifestSha256 != sha256(ManifestCodec.encode(model))) throw DownloadException(DownloadError.INVALID_PLAN)
                if (storage.verify(model.key) != Integrity.Valid) throw DownloadException(DownloadError.HASH_MISMATCH)
            } else {
                val cached = model.files.associate { file -> file.path to storage.hasVerifiedBlob(file) { ongoing(id) } }
                val required = current.plan.artifacts.filter { artifact -> artifact.files.keys.any { cached[it] != true } }
                val peak =
                    required.sumOf { it.size } + required.filter { it.format == ArtifactFormat.ZIP }.sumOf { artifact -> artifact.files.keys.sumOf { path -> model.files.single { it.path == path }.size } } +
                        model.files
                            .filter { cached[it.path] != true }
                            .distinctBy { it.sha256 }
                            .sumOf { it.size }
                reserve(id, peak)
                val available = mutableMapOf<String, Path>()
                val transferred = mutableMapOf<String, Path>()
                for ((i, artifact) in current.plan.artifacts.withIndex()) {
                    index = i
                    ongoing(id)
                    if (artifact !in required) continue
                    val path =
                        transferred[artifact.sha256] ?: part(current, artifact).also {
                            transfer(id, i, artifact, it)
                            transferred[artifact.sha256] = it
                        }
                    progress(id, i) { it.copy(bytes = artifact.size) }
                    if (artifact.format == ArtifactFormat.ZIP) {
                        change(id) { it.copy(phase = "EXTRACT") }
                        val mapping = artifact.files.entries.associate { (logical, zipPath) -> zipPath to model.files.single { it.path == logical } }
                        val extracted =
                            try {
                                SafeZip.extract(path, mapping, { file -> unpacked(current, file) }, policy) { ongoing(id) }
                            } catch (e: java.util.zip.ZipException) {
                                throw DownloadException(DownloadError.UNSAFE_ARCHIVE, e)
                            } catch (e: java.io.EOFException) {
                                throw DownloadException(DownloadError.UNSAFE_ARCHIVE, e)
                            }
                        artifact.files.forEach { (logical, entry) -> available[logical] = extracted.getValue(entry) }
                        disk.sync(disk.safe("unpack"))
                    } else {
                        available[artifact.files.keys.single()] = path
                    }
                }
                ongoing(id)
                change(id) { it.copy(status = DownloadStatus.INSTALLING, phase = "INSTALL") }
                synchronized(installMutex) {
                    installer(
                        current.plan.entry,
                        model.files.associate { file ->
                            file.path to {
                                val path = available[file.path] ?: throw IOException("cached blob disappeared")
                                Files.newInputStream(path, READ, NOFOLLOW_LINKS)
                            }
                        },
                    ) {
                        try {
                            ongoing(id)
                            false
                        } catch (_: InterruptedTransfer) {
                            true
                        }
                    }
                }
            }
            change(id) { it.copy(status = DownloadStatus.SUCCEEDED, intent = DownloadIntent.RUN, phase = "DONE", error = null) } // commit wins over a late cancel
            cleanup(current)
        } catch (e: Exception) {
            val interrupted = synchronized(mutex) { !running || job(id).intent != DownloadIntent.RUN || e is InterruptedTransfer || isClosed }
            if (interrupted) {
                val before = synchronized(mutex) { job(id) }
                change(id) {
                    it.copy(
                        status =
                            when (it.intent) {
                                DownloadIntent.CANCEL -> DownloadStatus.CANCELLED
                                DownloadIntent.PAUSE -> DownloadStatus.PAUSED
                                else -> DownloadStatus.QUEUED
                            },
                    )
                }
                if (before.intent == DownloadIntent.CANCEL) cleanup(before)
            } else {
                val code =
                    when (e) {
                        is DownloadException -> {
                            e.code
                        }

                        is CoreException -> {
                            when (e.code) {
                                ErrorCode.NO_SPACE -> DownloadError.NO_SPACE
                                ErrorCode.HASH_MISMATCH -> DownloadError.HASH_MISMATCH
                                ErrorCode.SIZE_MISMATCH -> DownloadError.SIZE_MISMATCH
                                else -> DownloadError.STORAGE_IO
                            }
                        }

                        is IOException -> {
                            DownloadError.NETWORK
                        }

                        else -> {
                            DownloadError.STORAGE_IO
                        }
                    }
                val before = synchronized(mutex) { job(id) }
                val terminal = code in setOf(DownloadError.NO_SPACE, DownloadError.AUTH_REQUIRED, DownloadError.UNSAFE_ARCHIVE, DownloadError.UNSUPPORTED_ARCHIVE, DownloadError.LOCAL_UNAVAILABLE, DownloadError.INVALID_PLAN) || before.attempts >= policy.maxAttempts
                if (index >= 0) {
                    val artifact = before.plan.artifacts[index]
                    val old = before.artifacts[index]
                    val switch = old.failures % 2 == 1 && artifact.sources.size > 1
                    if (switch || code in setOf(DownloadError.HASH_MISMATCH, DownloadError.SIZE_MISMATCH, DownloadError.SOURCE_CHANGED)) reset(id, index, part(before, artifact))
                    progress(id, index) { it.copy(failures = it.failures + 1, source = if (switch) (it.source + 1) % artifact.sources.size else it.source) }
                }
                if (terminal && code in setOf(DownloadError.UNSAFE_ARCHIVE, DownloadError.UNSUPPORTED_ARCHIVE)) cleanup(before)
                val backoff = minOf(policy.retryMaxMillis, policy.retryBaseMillis * (1L shl minOf(20, before.attempts - 1)))
                change(id) { it.copy(status = if (terminal) DownloadStatus.FAILED else DownloadStatus.RETRY_WAIT, error = code, retryAt = System.currentTimeMillis() + maxOf(backoff, (e as? DownloadException)?.retryAfterMillis ?: 0), phase = "WAIT") }
            }
        } finally {
            synchronized(mutex) {
                connections.remove(id)
                reservations.remove(id)
                active.remove(id)
            }
        }
    }

    private fun strongEtag(value: String?): String? = value?.takeIf { Regex("\"[^\r\n\"]{0,1024}\"").matches(it) }

    private fun lastModified(value: String?): String? =
        value?.takeIf {
            try {
                java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                true
            } catch (_: Exception) {
                false
            }
        }

    private fun transfer(
        id: String,
        index: Int,
        artifact: DownloadArtifact,
        path: Path,
    ) {
        if (verified(path, artifact.size, artifact.sha256) { ongoing(id) }) {
            progress(id, index) { it.copy(bytes = artifact.size) }
            return
        }
        val current = synchronized(mutex) { job(id).artifacts[index] }
        val source = artifact.sources[current.source]
        var offset = if (Files.exists(path, NOFOLLOW_LINKS)) Files.size(path) else 0
        val validator = current.etag?.takeIf { it.startsWith('"') && !it.startsWith("W/") } ?: current.modified
        if (offset > artifact.size || offset == artifact.size || source.kind == TransferKind.LOCAL || (offset > 0 && validator == null)) {
            reset(id, index, path)
            offset = 0
        }
        if (source.kind == TransferKind.LOCAL) {
            val input =
                try {
                    localFiles.open(source.location)
                } catch (e: Exception) {
                    throw DownloadException(DownloadError.LOCAL_UNAVAILABLE, e)
                }
            synchronized(mutex) { connections[id] = { input.close() } }
            input.use { copyBody(id, index, path, it, 0, artifact.size, artifact.size) }
        } else {
            http
                .open(source, offset, if (offset > 0) validator else null) { socket ->
                    synchronized(mutex) { connections[id] = socket }
                    ongoing(id)
                }.use { reply ->
                    val encoding = reply.header("Content-Encoding")
                    if (!encoding.isNullOrEmpty() && encoding != "identity") throw DownloadException(DownloadError.HTTP)
                    if (reply.code in setOf(401, 403)) throw DownloadException(DownloadError.AUTH_REQUIRED)
                    if (reply.code == 416) {
                        reset(id, index, path)
                        throw DownloadException(DownloadError.SOURCE_CHANGED)
                    }
                    if (reply.code !in setOf(200, 206)) {
                        val retry =
                            reply.header("Retry-After")?.let { value ->
                                value.toLongOrNull()?.coerceIn(0, policy.retryMaxMillis / 1000)?.times(1000)
                                    ?: try {
                                        (
                                            java.time.ZonedDateTime
                                                .parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                                                .toInstant()
                                                .toEpochMilli() - System.currentTimeMillis()
                                        ).coerceIn(0, policy.retryMaxMillis)
                                    } catch (_: Exception) {
                                        null
                                    }
                            }
                        throw DownloadException(DownloadError.HTTP, retryAfterMillis = retry)
                    }
                    var expected = artifact.size
                    if (reply.code == 206) {
                        if (offset == 0L || validator == null) throw DownloadException(DownloadError.SOURCE_CHANGED)
                        val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(reply.header("Content-Range").orEmpty()) ?: throw DownloadException(DownloadError.SOURCE_CHANGED)
                        val (start, end, total) = match.destructured
                        val a = start.toLongOrNull() ?: -1
                        val b = end.toLongOrNull() ?: -1
                        val t = total.toLongOrNull() ?: -1
                        if (a != offset || b < a || b >= artifact.size || t != artifact.size) throw DownloadException(DownloadError.SOURCE_CHANGED)
                        expected = b - a + 1
                        if ((current.etag != null && reply.header("ETag") != current.etag) || (current.etag == null && current.modified != null && reply.header("Last-Modified") != current.modified)) throw DownloadException(DownloadError.SOURCE_CHANGED)
                    } else if (offset > 0) {
                        reset(id, index, path)
                        offset = 0
                    } // server ignored Range / If-Range: full replacement, never append
                    reply.header("Content-Length")?.let { if (it.toLongOrNull() != expected) throw DownloadException(DownloadError.SOURCE_CHANGED) }
                    progress(id, index) { it.copy(bytes = offset, etag = strongEtag(reply.header("ETag")), modified = lastModified(reply.header("Last-Modified"))) }
                    reply.stream().use { copyBody(id, index, path, it, offset, expected, artifact.size) }
                }
        }
        if (Files.size(path) != artifact.size) throw IOException("partial response")
        change(id) { it.copy(phase = "VERIFY") }
        if (!verified(path, artifact.size, artifact.sha256) { ongoing(id) }) throw DownloadException(DownloadError.HASH_MISMATCH)
    }

    private fun copyBody(
        id: String,
        index: Int,
        path: Path,
        input: InputStream,
        offset: Long,
        responseBytes: Long,
        total: Long,
    ) {
        FileChannel.open(path, CREATE, WRITE, NOFOLLOW_LINKS).use { output ->
            if (offset == 0L) output.truncate(0)
            output.position(offset)
            var bytes = 0L
            var checkpoint = offset
            try {
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ongoing(id)
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), responseBytes - bytes + 1).toInt())
                    if (n < 0) break
                    if (n == 0 || bytes + n > responseBytes || offset + bytes + n > total) throw DownloadException(DownloadError.SIZE_MISMATCH)
                    if (usableBytes() < policy.safetyMarginBytes + n) throw DownloadException(DownloadError.NO_SPACE)
                    val data = ByteBuffer.wrap(buffer, 0, n)
                    while (data.hasRemaining()) {
                        ongoing(id)
                        output.write(data)
                    }
                    bytes += n
                    synchronized(mutex) {
                        val old = rates.getValue(id)
                        rates[id] = (old.first + n) to old.second
                    }
                    if (offset + bytes - checkpoint >= 256 * 1024) {
                        output.force(true)
                        progress(id, index) { it.copy(bytes = offset + bytes) }
                        checkpoint = offset + bytes
                    }
                }
                if (bytes != responseBytes) throw IOException("interrupted response")
            } finally {
                output.force(true)
                progress(id, index) { it.copy(bytes = output.size()) }
                disk.sync(path.parent)
            }
        }
    }

    override fun close() {
        stop()
        synchronized(mutex) { if (isClosed) return }
        workers.shutdown()
        if (!workers.awaitTermination((policy.readTimeoutMillis + policy.connectTimeoutMillis + 5000).toLong(), TimeUnit.MILLISECONDS)) throw CoreException(ErrorCode.BUSY, "transfers stopping")
        scheduler.shutdownNow()
        if (httpDelegate.isInitialized()) http.close()
        synchronized(mutex) {
            isClosed = true
            ownerLock.release()
            ownership.close()
        }
    }
}
