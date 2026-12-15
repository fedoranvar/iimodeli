package org.dom.iimodeli.core

/** Catalog-to-transfer mapping belongs to Core, shared by every owner UI. Missing facts fail closed. */
object DownloadPlans {
    fun fromEntry(
        entry: CatalogEntry,
        credentials: Map<String, String> = emptyMap(),
        mirrors: Map<String, List<String>> = emptyMap(),
    ): DownloadPlan {
        ManifestValidation.validate(entry.manifest)
        val model = entry.manifest
        val grouped = model.files.groupBy { file -> file.sourceIds.firstOrNull() ?: throw CoreException(ErrorCode.MISSING, "file source") }
        val artifacts =
            grouped.entries.mapIndexed { index, (id, files) ->
                val source = model.sources.single { it.id == id }
                val size = source.sizeBytes ?: throw CoreException(ErrorCode.MISSING, "source size")
                val hash = source.sha256 ?: throw CoreException(ErrorCode.MISSING, "source hash")
                val raw = files.size == 1 && files.single().size == size && files.single().sha256 == hash && source.archiveRoot == null
                if (!raw &&
                    !java.net
                        .URI(source.url)
                        .path
                        .lowercase()
                        .endsWith(".zip")
                ) {
                    throw CoreException(ErrorCode.INVALID_MANIFEST, "ZIP source required")
                }
                val urls = (listOf(source.url) + source.mirrors + mirrors[source.id].orEmpty()).distinct()
                val transfers =
                    urls.map { url ->
                        val uri = java.net.URI(url)
                        validateTransferUri(uri, allowLoopbackHttp = false)
                        val alias = credentials[url] ?: credentials[source.id]?.takeIf { origin(uri) == origin(java.net.URI(source.url)) }
                        TransferSource(url, credentialRef = alias)
                    }
                DownloadArtifact("a$index", size, hash, transfers, files.associate { it.path to if (raw) it.path else listOfNotNull(source.archiveRoot, it.path).joinToString("/") }, if (raw) ArtifactFormat.RAW else ArtifactFormat.ZIP)
            }
        return DownloadPlan(entry, artifacts).also(DownloadPlanCodec::validate)
    }
}
