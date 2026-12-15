package org.dom.iimodeli.sdk

import android.content.Context
import org.dom.iimodeli.core.*
import java.io.InputStream

/** Embedded manager facade. Catalog, transport, installer and CAS remain in the SDK/Core.
 * All methods are blocking IO. A client keeps one instance per application process.
 */
class ModelLibrary(
    context: Context,
) {
    val local = StandaloneModels(context.applicationContext)
    val downloads = AndroidDownloads.engine(context.applicationContext)

    fun catalog(query: String = ""): List<CatalogEntry> {
        val feed = javaClass.getResourceAsStream("/catalog/bundled-v1.json")!!.use { CatalogCodec.parse(it.readBytes()) }
        val origin = CatalogOrigin("bundled", feed.publisher, SourceTrust.BUNDLED)
        return feed.models.filter { it.name.contains(query, true) || it.family.contains(query, true) }.map { CatalogEntry(it, origin) }
    }

    fun installed(): List<ModelManifest> = local.models()

    fun download(entry: CatalogEntry): String = downloads.enqueue(DownloadPlans.fromEntry(entry))

    fun importFiles(
        entry: CatalogEntry,
        files: Map<String, () -> InputStream>,
    ): InstalledModel = local.importLocal(entry, files)

    fun remove(key: ModelKey): CollectionResult {
        local.core.forget(key)
        // Exposure journal protects every previously issued inode through this boot.
        return local.core.collectUnused()
    }
}
