package org.dom.iimodeli.core

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

@Serializable
enum class TransferKind { HTTPS, LOCAL }

/** A credential reference is an opaque local alias, never a token. Redirect targets are not persisted. */
@Serializable
data class TransferSource(
    val location: String,
    val kind: TransferKind = TransferKind.HTTPS,
    val credentialRef: String? = null,
)

@Serializable
enum class ArtifactFormat { RAW, ZIP }

/** files maps model logical path to ZIP entry path (RAW: the same single logical path). */
@Serializable
data class DownloadArtifact(
    val id: String,
    val size: Long,
    val sha256: String,
    val sources: List<TransferSource>,
    val files: Map<String, String>,
    val format: ArtifactFormat = ArtifactFormat.RAW,
)

@Serializable
data class DownloadPlan(
    val entry: CatalogEntry,
    val artifacts: List<DownloadArtifact>,
    @Required val schemaVersion: Int = 1,
)

/** Origins/trust are selected by the owner, not inferred from publisher JSON. */
object DownloadPlanCodec {
    fun encode(plan: DownloadPlan): ByteArray = Wire.encode(plan).also { validate(plan) }

    fun parse(bytes: ByteArray): DownloadPlan = Wire.decode<DownloadPlan>(bytes).also(::validate)

    fun validate(plan: DownloadPlan) {
        demand(plan.schemaVersion == 1, ErrorCode.SCHEMA_UNSUPPORTED)
        ManifestValidation.validate(plan.entry.manifest)
        val origin = plan.entry.origin
        ManifestValidation.identifier(origin.id)
        demand(origin.publisher == plan.entry.manifest.key.publisher && (origin.trust == SourceTrust.USER) == origin.publisher.startsWith("user."), ErrorCode.TRUST_VIOLATION)
        demand(plan.entry.manifest.availability == Availability.INSTALLABLE)
        demand(
            plan.artifacts.size in 1..128 && plan.artifacts
                .map { it.id }
                .distinct()
                .size == plan.artifacts.size,
        )
        val modelFiles =
            plan.entry.manifest.files
                .associateBy { it.path }
        val paths = plan.artifacts.flatMap { it.files.keys }
        demand(paths.size == paths.distinct().size && paths.toSet() == modelFiles.keys)
        var total = 0L
        for (artifact in plan.artifacts) {
            demand(Regex("[a-zA-Z0-9_-]{1,48}").matches(artifact.id))
            ManifestValidation.hash(artifact.sha256)
            demand(artifact.size in 1..ManifestValidation.MAX_TOTAL_BYTES && artifact.size <= ManifestValidation.MAX_TOTAL_BYTES - total)
            total += artifact.size
            demand(artifact.sources.size in 1..8 && artifact.files.isNotEmpty())
            demand(
                artifact.files.values
                    .distinct()
                    .size == artifact.files.size,
            )
            artifact.files.values.forEach(ManifestValidation::path)
            if (artifact.format == ArtifactFormat.RAW) {
                val file = modelFiles.getValue(artifact.files.keys.single())
                demand(artifact.files.getValue(file.path) == file.path && artifact.size == file.size && artifact.sha256 == file.sha256)
            }
            for (source in artifact.sources) {
                demand(source.location.length in 1..4096 && '\u0000' !in source.location)
                source.credentialRef?.let { demand(Regex("[a-zA-Z0-9_.-]{1,64}").matches(it)) }
                if (source.kind == TransferKind.LOCAL) {
                    demand(source.credentialRef == null)
                } else {
                    val uri = URI(source.location)
                    validateTransferUri(uri, allowLoopbackHttp = true)
                    // Signed redirect URLs stay in memory; initial plans must not persist obvious URL credentials.
                    val query = uri.rawQuery.orEmpty().lowercase()
                    demand(!Regex("(^|&)([^=&]*(token|password|signature|secret|credential|api[_-]?key|x-amz-|x-goog-)[^=&]*)=").containsMatchIn(query), ErrorCode.TRUST_VIOLATION, "URL credentials forbidden")
                }
            }
        }
        demand(Wire.encode(plan).size <= 48 * 1024, ErrorCode.LIMIT_EXCEEDED, "plan bytes")
    }
}

object DownloadSources {
    private fun segment(s: String): String {
        demand(s.isNotEmpty() && s !in listOf(".", "..") && '/' !in s && '\\' !in s && s.length <= 512)
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }

    fun huggingFace(
        repo: String,
        revision: String,
        path: String,
        credentialRef: String? = null,
    ): TransferSource {
        val parts = repo.split('/')
        demand(parts.size == 2)
        ManifestValidation.path(path)
        return TransferSource("https://huggingface.co/${parts.joinToString("/") { segment(it) }}/resolve/${segment(revision)}/${path.split('/').joinToString("/") { segment(it) }}", credentialRef = credentialRef)
    }

    fun githubRelease(
        owner: String,
        repository: String,
        tag: String,
        asset: String,
        credentialRef: String? = null,
    ): TransferSource = TransferSource("https://github.com/${segment(owner)}/${segment(repository)}/releases/download/${segment(tag)}/${segment(asset)}", credentialRef = credentialRef)

    fun githubAsset(
        owner: String,
        repository: String,
        assetId: Long,
        credentialRef: String? = null,
    ): TransferSource {
        demand(assetId > 0)
        return TransferSource("https://api.github.com/repos/${segment(owner)}/${segment(repository)}/releases/assets/$assetId", credentialRef = credentialRef)
    }

    fun local(path: Path): TransferSource = TransferSource(path.toAbsolutePath().toString(), TransferKind.LOCAL)
}

fun interface DownloadCredentials {
    fun token(
        reference: String,
        origin: String,
    ): String?
}

fun interface DownloadLocalFiles {
    fun open(reference: String): InputStream
}

internal val pathLocalFiles =
    DownloadLocalFiles { name ->
        val path =
            java.nio.file.Paths
                .get(name)
        demand(Files.isRegularFile(path, NOFOLLOW_LINKS), ErrorCode.MISSING)
        Files.newInputStream(path, READ, NOFOLLOW_LINKS)
    }

internal fun origin(uri: URI): String =
    "${uri.scheme.lowercase()}://${uri.host.lowercase()}:${if (uri.port >= 0) {
        uri.port
    } else if (uri.scheme == "https") {
        443
    } else {
        80
    }}"

internal fun validateTransferUri(
    uri: URI,
    allowLoopbackHttp: Boolean,
) {
    demand(uri.isAbsolute && uri.host != null && uri.userInfo == null && uri.fragment == null, subject = "download URL")
    val loopback = uri.host in setOf("127.0.0.1", "[::1]", "::1", "localhost")
    demand(uri.scheme == "https" || (allowLoopbackHttp && uri.scheme == "http" && loopback), ErrorCode.TRUST_VIOLATION, "HTTPS required")
    demand(uri.port in -1..65535 && uri.port != 0)
}
