package org.dom.iimodeli.provider

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import org.dom.iimodeli.core.CoreException
import org.dom.iimodeli.core.InstalledModel
import org.dom.iimodeli.core.StandaloneStorageProvider
import org.dom.iimodeli.sdk.Protocol
import org.dom.iimodeli.sdk.SdkException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

internal fun fail(code: String): Nothing = throw SdkException(code)

internal fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal data class Identity(
    val packageName: String,
    val uid: Int,
    val certificates: String,
    val installed: Long,
) {
    val key: String get() = "$packageName:$uid:$certificates:$installed"
}

internal data class PendingDownload(
    val identity: Identity,
    val plan: org.dom.iimodeli.core.DownloadPlan?,
    val resumeId: String?,
)

internal data class Lease(
    val id: String,
    val identity: Identity,
    val snapshot: String,
    val path: String,
)

data class OwnerClient(
    val packageName: String,
    val uid: Int,
    val certificates: String,
    val allowed: Boolean,
    val leases: Int,
    val snapshots: List<String>,
    val registrationId: String,
)

/** Single process store coordinator; all IPC and owner mutations serialize here, then take Core's file lock. */
class ProviderStore private constructor(
    private val context: Context,
) {
    private val core =
        org.dom.iimodeli.sdk.AndroidStore
            .open(context)
    private var downloader: org.dom.iimodeli.core.DownloadEngine? = null

    @Synchronized
    @JvmOverloads
    fun downloads(
        policy: org.dom.iimodeli.core.DownloadPolicy =
            org.dom.iimodeli.core
                .DownloadPolicy(),
    ): org.dom.iimodeli.core.DownloadEngine {
        downloader?.takeUnless { it.isClosed }?.let { return it }
        return org.dom.iimodeli.sdk.AndroidDownloads
            .create(context, core, policy) { entry, files, cancelled ->
                synchronized(this) { core.importLocal(entry, files, cancelled) }
            }.also { downloader = it }
    }

    @Synchronized
    fun collectUnused(): org.dom.iimodeli.core.CollectionResult {
        if (leases.isNotEmpty()) fail("BUSY")
        return core.collectUnused()
    }

    private val stateFile = File(context.noBackupFilesDir.canonicalFile, "access-v1.json")
    private val approved = linkedMapOf<String, Identity>()
    private val known = linkedMapOf<String, Identity>()
    private val leases = linkedMapOf<String, Lease>()
    private val live = mutableMapOf<String, Pair<IBinder, IBinder.DeathRecipient>>()
    private val pending = mutableMapOf<String, Identity>()
    private val pendingDownloads = mutableMapOf<String, PendingDownload>()
    private var healthy = true
    private val boot = File("/proc/sys/kernel/random/boot_id").readText().trim().also { require(it.isNotBlank()) }

    companion object {
        @Volatile private var instance: ProviderStore? = null

        fun get(context: Context): ProviderStore =
            instance ?: synchronized(this) {
                instance ?: ProviderStore(context.applicationContext).also { instance = it }
            }
    }

    init {
        if (stateFile.exists()) {
            require(
                !java.nio.file.Files
                    .isSymbolicLink(stateFile.toPath()),
            )
            require(stateFile.length() in 1..(4L * 1024 * 1024))
            val state = JSONObject(stateFile.readText())
            require(state.getInt("version") == 1)
            val grants = state.getJSONArray("approved")
            require(grants.length() <= 256)
            for (i in 0 until grants.length()) {
                val identity = decodeIdentity(grants.getJSONObject(i))
                require(approved.put(identity.key, identity) == null)
            }
            approved.forEach { (key, value) -> known[key] = value }
            state.optJSONArray("known")?.let { items ->
                require(items.length() <= 256)
                for (i in 0 until items.length()) {
                    val id = decodeIdentity(items.getJSONObject(i))
                    known[id.key] = id
                }
            }
            val pins = state.getJSONArray("leases")
            require(pins.length() <= 512)
            for (i in 0 until pins.length()) {
                val item = pins.getJSONObject(i)
                val id = item.getString("id")
                require(UUID.fromString(id).toString() == id)
                val lease = Lease(id, decodeIdentity(item.getJSONObject("identity")), item.getString("snapshot"), item.getString("path"))
                require(leases.put(id, lease) == null)
            }
            // Old FD/mmap cannot survive reboot. Same-boot provider restart leaves uncertain pins.
            if (state.getString("boot") != boot) {
                leases.clear()
                save()
            }
        }
        // A pending file is never committed. Do not recover from it over a corrupt committed file.
        java.nio.file.Files
            .deleteIfExists(File(stateFile.parentFile, stateFile.name + ".pending").toPath())
    }

    private fun encodeIdentity(id: Identity): JSONObject =
        JSONObject()
            .put("package", id.packageName)
            .put("uid", id.uid)
            .put("certificates", id.certificates)
            .put("installed", id.installed)

    private fun decodeIdentity(value: JSONObject): Identity = Identity(value.getString("package"), value.getInt("uid"), value.getString("certificates"), value.getLong("installed"))

    private fun save() {
        if (!healthy) fail("CORRUPT_METADATA")
        try {
            val state =
                JSONObject()
                    .put("version", 1)
                    .put("boot", boot)
                    .put("approved", JSONArray(approved.values.map(::encodeIdentity)))
                    .put("known", JSONArray(known.values.map(::encodeIdentity)))
                    .put(
                        "leases",
                        JSONArray(
                            leases.values.map {
                                JSONObject()
                                    .put("id", it.id)
                                    .put("identity", encodeIdentity(it.identity))
                                    .put("snapshot", it.snapshot)
                                    .put("path", it.path)
                            },
                        ),
                    )
            val bytes = state.toString().toByteArray()
            require(bytes.size <= 4 * 1024 * 1024)
            val temp = File(stateFile.parentFile, stateFile.name + ".pending")
            java.nio.file.Files
                .deleteIfExists(temp.toPath())
            FileOutputStream(temp).use {
                it.write(bytes)
                it.fd.sync()
            }
            Os.rename(temp.path, stateFile.path)
            val directory = Os.open(stateFile.parent!!, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            try {
                require(OsConstants.S_ISDIR(Os.fstat(directory).st_mode))
                Os.fsync(directory)
            } finally {
                Os.close(directory)
            }
        } catch (e: Exception) {
            healthy = false
            throw e
        }
    }

    @Suppress("DEPRECATION")
    internal fun identity(
        uid: Int,
        packageName: String,
    ): Identity {
        val pm = context.packageManager
        val packages = pm.getPackagesForUid(uid) ?: fail("PERMISSION_DENIED")
        // Shared UID cannot distinguish packages. Isolated UIDs have no package identity.
        if (packages.size != 1 || packages.single() != packageName) fail("PERMISSION_DENIED")
        val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        if (info.applicationInfo!!.uid != uid) fail("PERMISSION_DENIED")
        val signing = info.signingInfo ?: fail("PERMISSION_DENIED")
        // Pin the exact current signer set. Rotation is fail-closed and needs fresh consent.
        val certificates =
            signing.apkContentsSigners
                .map { digest(it.toByteArray()) }
                .sorted()
                .joinToString(",")
        if (certificates.isEmpty()) fail("PERMISSION_DENIED")
        return Identity(packageName, uid, certificates, info.firstInstallTime)
    }

    private fun authorize(id: Identity) {
        if (!healthy) fail("CORRUPT_METADATA")
        if (approved[id.key] != id) fail("PERMISSION_DENIED")
    }

    private fun model(snapshot: String): InstalledModel = core.installed().singleOrNull { it.manifestSha256 == snapshot } ?: fail("MISSING")

    @Synchronized internal fun request(id: Identity): PendingIntent {
        known.entries.removeAll { it.value.packageName == id.packageName && it.key != id.key }
        if (known.size >= 256 && id.key !in known) fail("BUSY")
        known[id.key] = id
        save()
        pending.entries.removeAll { it.value.uid == id.uid }
        if (pending.size >= 32) fail("BUSY")
        val token = UUID.randomUUID().toString()
        pending[token] = id
        return PendingIntent.getActivity(context, 0, Intent(context, ConsentActivity::class.java).setData(Uri.parse("iimodeli-consent:$token")), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }

    @Synchronized internal fun pending(token: String): Identity = pending[token] ?: fail("MISSING")

    @Synchronized internal fun decide(
        token: String,
        allow: Boolean,
    ) {
        val id = pending.remove(token) ?: fail("MISSING")
        if (identity(id.uid, id.packageName) != id) fail("PERMISSION_DENIED")
        if (allow) {
            if (approved.size >= 256 && id.key !in approved) fail("BUSY")
            approved[id.key] = id
            save()
        }
    }

    @Synchronized internal fun registrations(): List<Identity> = approved.values.toList()

    @Synchronized fun revoke(packageName: String) {
        approved.entries.removeAll { it.value.packageName == packageName }
        pending.entries.removeAll { it.value.packageName == packageName }
        pendingDownloads.entries.removeAll { it.value.identity.packageName == packageName }
        save() // revoke durable authorization before touching ephemeral URI grants
        leases.values.filter { it.identity.packageName == packageName }.forEach { context.revokeUriPermission(uri(it.id), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        // Revocation cannot close remote FDs/mappings; keep lease pins until release/death/reboot.
    }

    /** Owner-only import entry point; all owner mutations share the lease coordinator. */
    @Synchronized
    fun importLocal(
        entry: org.dom.iimodeli.core.CatalogEntry,
        files: Map<String, () -> java.io.InputStream>,
    ): InstalledModel = core.importLocal(entry, files)

    @Synchronized
    fun verify(key: org.dom.iimodeli.core.ModelKey): org.dom.iimodeli.core.Integrity = core.verify(key)

    @Synchronized fun forget(snapshot: String) {
        if (!healthy) fail("CORRUPT_METADATA")
        if (leases.values.any { it.snapshot == snapshot }) fail("BUSY")
        core.forget(model(snapshot).manifest.key) // no physical deletion/GC in Stage 2
    }

    private fun downloadOwner(id: Identity): String = digest(id.key.toByteArray())

    private fun ownDownload(
        id: Identity,
        jobId: String,
    ): org.dom.iimodeli.core.DownloadSnapshot = downloads().snapshots().find { it.id == jobId && it.owner == downloadOwner(id) } ?: fail("PERMISSION_DENIED")

    private fun requestDownload(
        id: Identity,
        plan: org.dom.iimodeli.core.DownloadPlan?,
        resumeId: String?,
    ): PendingIntent {
        pendingDownloads.entries.removeAll { it.value.identity.uid == id.uid }
        if (pendingDownloads.size >= 32) fail("BUSY")
        val validated =
            plan?.let { candidate ->
                // Client requests may not read arbitrary host local files or use host credential aliases.
                candidate.artifacts.flatMap { it.sources }.forEach { source ->
                    if (source.kind != org.dom.iimodeli.core.TransferKind.HTTPS || source.credentialRef != null || java.net.URI(source.location).scheme != "https") fail("PERMISSION_DENIED")
                }
                if (candidate.entry.origin.trust == org.dom.iimodeli.core.SourceTrust.BUNDLED) {
                    val bytes = javaClass.classLoader!!.getResourceAsStream("catalog/bundled-v1.json")!!.use { it.readBytes() }
                    val trusted =
                        org.dom.iimodeli.core.CatalogCodec.parse(bytes).models.singleOrNull {
                            org.dom.iimodeli.core.ManifestCodec
                                .encode(it)
                                .contentEquals(
                                    org.dom.iimodeli.core.ManifestCodec
                                        .encode(candidate.entry.manifest),
                                )
                        } ?: fail("TRUST_VIOLATION")
                    candidate.copy(
                        entry =
                            org.dom.iimodeli.core
                                .CatalogEntry(
                                    trusted,
                                    org.dom.iimodeli.core
                                        .CatalogOrigin("bundled", trusted.key.publisher, org.dom.iimodeli.core.SourceTrust.BUNDLED),
                                ),
                    )
                } else {
                    candidate
                }
            }
        if (resumeId != null) ownDownload(id, resumeId)
        val token = UUID.randomUUID().toString()
        pendingDownloads[token] = PendingDownload(id, validated, resumeId)
        return PendingIntent.getActivity(context, 0, Intent(context, DownloadConsentActivity::class.java).setData(Uri.parse("iimodeli-download:$token")), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
    }

    @Synchronized internal fun pendingDownload(token: String): PendingDownload = pendingDownloads[token] ?: fail("MISSING")

    @Synchronized internal fun decideDownload(
        token: String,
        allow: Boolean,
    ): String? {
        val request = pendingDownloads.remove(token) ?: fail("MISSING")
        val id = request.identity
        if (!allow) return null
        if (identity(id.uid, id.packageName) != id) fail("PERMISSION_DENIED")
        authorize(id)
        return if (request.resumeId != null) {
            ownDownload(id, request.resumeId)
            downloads().resume(request.resumeId)
            request.resumeId
        } else {
            downloads().enqueue(request.plan!!, downloadOwner(id))
        }
    }

    @Synchronized internal fun dispatch(
        uid: Int,
        input: Bundle,
    ): Bundle {
        if (!healthy) fail("CORRUPT_METADATA")
        if (input.getInt("version") != Protocol.VERSION) fail("PROTOCOL_UNSUPPORTED")
        val id = identity(uid, input.getString("package") ?: fail("PERMISSION_DENIED"))
        val reply = Bundle()
        when (input.getString("op")) {
            "hello" -> {
                reply.putInt("minVersion", 1)
                reply.putInt("maxVersion", 1)
                reply.putInt("maxWireBytes", Protocol.MAX_WIRE_BYTES)
                reply.putString("capabilities", "readonly-fd,leases,consent,offline,download-queue,conservative-gc")
            }

            "request" -> {
                reply.putParcelable("consent", request(id))
            }

            "release" -> {
                val token = input.getString("lease") ?: fail("MISSING")
                val lease = leases[token]
                if (lease != null && lease.identity != id) fail("PERMISSION_DENIED")
                if (lease != null) release(token)
            }

            else -> {
                authorize(id)
                when (input.getString("op")) {
                    "request-download" -> {
                        val plan =
                            org.dom.iimodeli.core.DownloadPlanCodec
                                .parse(input.getByteArray("plan") ?: fail("INVALID_REQUEST"))
                        reply.putParcelable("consent", requestDownload(id, plan, null))
                    }

                    "request-download-resume" -> {
                        reply.putParcelable("consent", requestDownload(id, null, input.getString("job") ?: fail("INVALID_REQUEST")))
                    }

                    "download-list" -> {
                        val offset = input.getInt("offset")
                        if (offset < 0) fail("INVALID_REQUEST")
                        reply.putByteArray(
                            "jobs",
                            org.dom.iimodeli.core.DownloadSnapshotsCodec
                                .encode(
                                    downloads()
                                        .snapshots()
                                        .filter { it.owner == downloadOwner(id) }
                                        .drop(offset)
                                        .take(16),
                                ),
                        )
                    }

                    "download-pause" -> {
                        val jobId = input.getString("job") ?: fail("INVALID_REQUEST")
                        ownDownload(id, jobId)
                        downloads().pause(jobId)
                    }

                    "download-cancel" -> {
                        val jobId = input.getString("job") ?: fail("INVALID_REQUEST")
                        ownDownload(id, jobId)
                        downloads().cancel(jobId)
                    }

                    "list" -> {
                        val offset = input.getInt("offset")
                        if (offset < 0) fail("INVALID_REQUEST")
                        val models = core.installed().sortedBy { it.manifestSha256 }
                        reply.putStringArrayList("snapshots", ArrayList(models.drop(offset).take(16).map { it.manifestSha256 }))
                        reply.putBoolean("more", models.size.toLong() > offset.toLong() + 16)
                    }

                    "manifest" -> {
                        val bytes =
                            org.dom.iimodeli.core.ManifestCodec
                                .encode(model(input.getString("snapshot") ?: fail("MISSING")).manifest)
                        if (bytes.size > 48 * 1024) fail("LIMIT_EXCEEDED")
                        reply.putByteArray("manifest", bytes)
                    }

                    "acquire" -> {
                        if (leases.size >= 512 || leases.values.count { it.identity == id } >= 32) fail("BUSY")
                        val snapshot = input.getString("snapshot") ?: fail("MISSING")
                        val m = model(snapshot)
                        val path = input.getString("path") ?: fail("MISSING")
                        val file = m.manifest.files.singleOrNull { it.path == path } ?: fail("MISSING")
                        val lifetime = input.getBinder("lifetime") ?: fail("INVALID_REQUEST")
                        val lease = Lease(UUID.randomUUID().toString(), id, snapshot, path)
                        val death = IBinder.DeathRecipient { synchronized(this) { release(lease.id) } }
                        lifetime.linkToDeath(death, 0)
                        leases[lease.id] = lease
                        live[lease.id] = lifetime to death
                        save() // pin is committed before URI or FD can leave the host
                        try {
                            context.grantUriPermission(id.packageName, uri(lease.id), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (e: Exception) {
                            release(lease.id)
                            throw e
                        }
                        reply.putString("lease", lease.id)
                        reply.putString("uri", uri(lease.id).toString())
                        reply.putLong("size", file.size)
                    }

                    else -> {
                        fail("INVALID_REQUEST")
                    }
                }
            }
        }
        return reply
    }

    @Synchronized private fun release(token: String) {
        if (!healthy) return // retain durable pin; restart is required after uncertain IO commit
        val old = leases.remove(token) ?: return
        live.remove(token)?.let { (binder, death) -> binder.unlinkToDeath(death, 0) }
        save()
        context.revokeUriPermission(uri(old.id), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun uri(token: String): Uri =
        Uri
            .Builder()
            .scheme("content")
            .authority(context.packageName + ".models")
            .appendPath("lease")
            .appendPath(token)
            .build()

    @Synchronized internal fun open(
        uid: Int,
        requested: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        if (mode != "r" || requested.scheme != "content" || requested.authority != (context.packageName + ".models") || requested.query != null || requested.fragment != null || requested.pathSegments.size != 2 || requested.pathSegments[0] != "lease") fail("PERMISSION_DENIED")
        val lease = leases[requested.lastPathSegment] ?: fail("MISSING")
        if (requested != uri(lease.id)) fail("PERMISSION_DENIED")
        if (identity(uid, lease.identity.packageName) != lease.identity) fail("PERMISSION_DENIED")
        authorize(lease.identity)
        if (!live.containsKey(lease.id)) fail("BUSY") // same-boot restart: uncertain pin, never implicitly reopen
        val m = model(lease.snapshot)
        return core.withVerifiedFile(m.manifest.key, lease.path) { ParcelFileDescriptor.open(it.toFile(), ParcelFileDescriptor.MODE_READ_ONLY) }
    }

    @Synchronized fun installedModels(): List<InstalledModel> = core.installed()

    @Synchronized fun spaceUsage(): org.dom.iimodeli.core.SpaceUsage = core.usage()

    @Synchronized fun clients(): List<OwnerClient> =
        (known.values + leases.values.map { it.identity }).distinctBy { it.key }.map { id ->
            val owned = leases.values.filter { it.identity == id }
            OwnerClient(id.packageName, id.uid, id.certificates, approved[id.key] == id, owned.size, owned.map { it.snapshot }.distinct(), digest(id.key.toByteArray()))
        }

    /** Called only for a confirmed, protected PACKAGE_REMOVED broadcast; never discard lease pins. */
    @Synchronized fun packageRemoved(packageName: String) {
        revoke(packageName)
        if (leases.values.none { it.identity.packageName == packageName }) {
            known.entries.removeAll { it.value.packageName == packageName }
            save()
        }
    }

    @Synchronized fun setAccess(
        packageName: String,
        allow: Boolean,
    ) {
        if (!allow) return revoke(packageName)
        val candidates = known.values.filter { it.packageName == packageName }
        val id =
            candidates.singleOrNull { candidate ->
                try {
                    identity(candidate.uid, packageName) == candidate
                } catch (_: Exception) {
                    false
                }
            } ?: fail("PERMISSION_DENIED")
        approved[id.key] = id
        save()
    }

    @Synchronized fun diagnostics(): Bundle =
        Bundle().apply {
            putInt("leases", leases.size)
            putInt("live", live.size)
            putInt("approved", approved.size)
            putBoolean("healthy", healthy)
        }
}
