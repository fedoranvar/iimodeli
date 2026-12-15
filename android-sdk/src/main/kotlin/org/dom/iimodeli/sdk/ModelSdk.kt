package org.dom.iimodeli.sdk

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import org.dom.iimodeli.core.CatalogEntry
import org.dom.iimodeli.core.InstalledModel
import org.dom.iimodeli.core.ModelKey
import org.dom.iimodeli.core.StandaloneStorageProvider
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Common explicit backend API. Model descriptors are metadata; runtime remains with the caller. */
interface ModelAccess : AutoCloseable {
    val mode: org.dom.iimodeli.core.StorageMode

    fun models(): List<org.dom.iimodeli.core.ModelManifest>

    fun open(
        key: ModelKey,
        logicalPath: String,
    ): ModelFileHandle
}

/** Runtime must unload and close every derived FD/mmap before close(). Never forward handles to another UID. */
class ModelFileHandle internal constructor(
    val descriptor: ParcelFileDescriptor,
    val size: Long,
    val leaseToken: String? = null,
    private val release: () -> Unit,
) : AutoCloseable {
    private var descriptorClosed = false
    private var released = false

    @Synchronized
    override fun close() {
        if (!descriptorClosed) {
            descriptor.close()
            descriptorClosed = true
        }
        if (!released) {
            release()
            released = true
        }
    }
}

/** Android's libcore forbids Files.getFileStore; keep Core's space preflight via StatFs. */
object AndroidStore {
    fun open(context: Context): StandaloneStorageProvider {
        val root = File(context.noBackupFilesDir, "models").canonicalFile
        return StandaloneStorageProvider(
            root.toPath(),
            org.dom.iimodeli.core
                .StorageLimits(),
            exposureEpoch = AndroidDownloads.bootEpoch(),
        ) {
            android.os.StatFs(root.path).availableBytes
        }
    }
}

/** Standalone has no package lookup, connection, permission request, or implicit import. */
class StandaloneModels(
    context: Context,
) : ModelAccess {
    override val mode = org.dom.iimodeli.core.StorageMode.STANDALONE

    override fun models(): List<org.dom.iimodeli.core.ModelManifest> = core.installed().map { it.manifest }

    override fun close() {}

    val core = AndroidStore.open(context)

    fun importLocal(
        entry: CatalogEntry,
        files: Map<String, () -> InputStream>,
    ): InstalledModel = core.importLocal(entry, files)

    override fun open(
        key: ModelKey,
        logicalPath: String,
    ): ModelFileHandle =
        core.withVerifiedFile(key, logicalPath) { path ->
            val fd = ParcelFileDescriptor.open(path.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
            ModelFileHandle(fd, fd.statSize) {}
        }
}

/** Explicit Shared backend. Connect/calls run on an IO thread. No silent Standalone fallback. */
class SharedModels private constructor(
    private val context: Context,
    private val hostPackage: String,
    private val expectedHostSigners: Set<String>,
) : ModelAccess {
    override val mode = org.dom.iimodeli.core.StorageMode.SHARED

    override fun models(): List<org.dom.iimodeli.core.ModelManifest> {
        val models = mutableListOf<org.dom.iimodeli.core.ModelManifest>()
        var offset = 0
        do {
            val page = list(offset)
            val snapshots = page.getStringArrayList("snapshots") ?: throw SdkException("PROTOCOL_UNSUPPORTED")
            for (snapshot in snapshots) {
                val bytes = command("manifest") { putString("snapshot", snapshot) }.getByteArray("manifest") ?: throw SdkException("PROTOCOL_UNSUPPORTED")
                val hash =
                    java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest(bytes)
                        .joinToString("") { "%02x".format(it) }
                if (hash != snapshot) throw SdkException("HASH_MISMATCH")
                models +=
                    org.dom.iimodeli.core.ManifestCodec
                        .parse(bytes)
            }
            offset += snapshots.size
            if (offset > 1000 || (page.getBoolean("more") && snapshots.isEmpty())) throw SdkException("LIMIT_EXCEEDED")
        } while (page.getBoolean("more"))
        return models
    }

    override fun open(
        key: ModelKey,
        logicalPath: String,
    ): ModelFileHandle {
        val model = models().singleOrNull { it.key == key } ?: throw SdkException("MISSING")
        val snapshot =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(
                    org.dom.iimodeli.core.ManifestCodec
                        .encode(model),
                ).joinToString("") { "%02x".format(it) }
        return open(snapshot, logicalPath)
    }

    private val gate = CountDownLatch(1)
    private val lifetime = Binder()

    @Volatile private var remote: IBinder? = null

    @Volatile private var connectionError: String? = null
    private var bound = false
    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                binder: IBinder,
            ) {
                try {
                    if (name.packageName != hostPackage || name.className != Protocol.SERVICE) throw SdkException("HOST_IDENTITY_MISMATCH")
                    verifyHost()
                    connectionError = null
                    remote = binder
                } catch (e: Exception) {
                    connectionError = if (e is SdkException) e.code else "HOST_UNAVAILABLE"
                    remote = null
                } finally {
                    gate.countDown()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                remote = null
            }

            override fun onNullBinding(name: ComponentName) {
                gate.countDown()
            }

            override fun onBindingDied(name: ComponentName) {
                remote = null
                gate.countDown()
            }
        }

    companion object {
        @Suppress("DEPRECATION")
        fun connect(
            context: Context,
            expectedHostSigners: Set<String>,
            hostPackage: String = Protocol.HOST,
            timeoutMillis: Long = 5000,
        ): SharedModels {
            if (expectedHostSigners.isEmpty()) throw SdkException("HOST_IDENTITY_MISMATCH")
            val sdk = SharedModels(context.applicationContext, hostPackage, expectedHostSigners.toSet())
            try {
                sdk.verifyHost()
                sdk.bound = sdk.context.bindService(Intent().setComponent(ComponentName(hostPackage, Protocol.SERVICE)), sdk.connection, Context.BIND_AUTO_CREATE)
                if (!sdk.bound || !sdk.gate.await(timeoutMillis, TimeUnit.MILLISECONDS)) throw SdkException("HOST_UNAVAILABLE")
                sdk.connectionError?.let { throw SdkException(it) }
                if (sdk.remote == null) throw SdkException("HOST_UNAVAILABLE")
                sdk.command("hello")
                return sdk
            } catch (e: Exception) {
                sdk.close()
                throw if (e is SdkException) e else SdkException("HOST_UNAVAILABLE", e)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyHost() {
        val info = context.packageManager.getPackageInfo(hostPackage, PackageManager.GET_SIGNING_CERTIFICATES)
        val actual =
            info.signingInfo
                ?.apkContentsSigners
                ?.map { signature ->
                    java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest(signature.toByteArray())
                        .joinToString("") { "%02x".format(it) }
                }?.toSet()
        if (actual != expectedHostSigners) throw SdkException("HOST_IDENTITY_MISMATCH")
        if (context.packageManager.resolveContentProvider(hostPackage + ".models", 0)?.packageName != hostPackage) throw SdkException("HOST_IDENTITY_MISMATCH")
    }

    /** Idempotent release can reconnect after provider death. It never acquires or copies a model. */
    fun releaseLease(token: String) {
        try {
            command("release") { putString("lease", token) }
        } catch (e: SdkException) {
            if (e.code != "HOST_UNAVAILABLE") throw e
            connect(context, expectedHostSigners, hostPackage).use { session ->
                session.command("release") { putString("lease", token) }
            }
        }
    }

    fun command(
        op: String,
        fill: Bundle.() -> Unit = {},
    ): Bundle {
        val request =
            Protocol.request(op).apply {
                putString("package", context.packageName)
                putBinder("lifetime", lifetime)
                fill()
            }
        return Protocol.call(remote ?: throw SdkException(connectionError ?: "HOST_UNAVAILABLE"), request)
    }

    @Suppress("DEPRECATION")
    fun requestAccess(): PendingIntent = command("request").getParcelable("consent") ?: throw SdkException("PROTOCOL_UNSUPPORTED")

    fun list(offset: Int = 0): Bundle = command("list") { putInt("offset", offset) }

    fun open(
        snapshot: String,
        logicalPath: String,
    ): ModelFileHandle {
        val reply =
            command("acquire") {
                putString("snapshot", snapshot)
                putString("path", logicalPath)
            }
        val lease = reply.getString("lease") ?: throw SdkException("PROTOCOL_UNSUPPORTED")
        var fd: ParcelFileDescriptor? = null
        try {
            val uri = Uri.parse(reply.getString("uri")!!)
            if (uri.authority != hostPackage + ".models" || uri.scheme != "content") throw SdkException("HOST_IDENTITY_MISMATCH")
            fd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw SdkException("MISSING")
            val stat = Os.fstat(fd.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size != reply.getLong("size")) throw SdkException("NON_SEEKABLE")
            Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET)
            return ModelFileHandle(fd, stat.st_size, lease) { releaseLease(lease) }
        } catch (e: Exception) {
            fd?.close()
            try {
                releaseLease(lease)
            } catch (_: Exception) {
                // durable pin remains on failure
            }
            throw if (e is SdkException) e else SdkException(if (e is SecurityException) "PERMISSION_DENIED" else "STORAGE_IO", e)
        }
    }

    /** Returns owner consent, never silently starts network work in another app. */
    @Suppress("DEPRECATION")
    fun requestDownload(plan: org.dom.iimodeli.core.DownloadPlan): PendingIntent =
        command("request-download") {
            putByteArray(
                "plan",
                org.dom.iimodeli.core.DownloadPlanCodec
                    .encode(plan),
            )
        }.getParcelable("consent") ?: throw SdkException("PROTOCOL_UNSUPPORTED")

    fun downloads(offset: Int = 0): List<org.dom.iimodeli.core.DownloadSnapshot> =
        org.dom.iimodeli.core.DownloadSnapshotsCodec.parse(
            command("download-list") { putInt("offset", offset) }.getByteArray("jobs") ?: throw SdkException("PROTOCOL_UNSUPPORTED"),
        )

    fun pauseDownload(id: String) {
        command("download-pause") { putString("job", id) }
    }

    fun cancelDownload(id: String) {
        command("download-cancel") { putString("job", id) }
    }

    @Suppress("DEPRECATION")
    fun requestResumeDownload(id: String): PendingIntent =
        command("request-download-resume") {
            putString("job", id)
        }.getParcelable("consent") ?: throw SdkException("PROTOCOL_UNSUPPORTED")

    override fun close() {
        // Outstanding handles still own their leases. Disconnect does not imply runtime unload.
        if (bound) {
            context.unbindService(connection)
            bound = false
        }
    }
}
