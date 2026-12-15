package org.dom.iimodeli.core

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

class GuiContractsTest {
    @Test fun mirrorCredentialsAreScopedToTheirOwnOrigin() {
        val model = fixture(paths = listOf("data.bin"))
        val file = model.files.single()
        val source = ModelSource("data", "https://origin.example/data", "rev", mirrors = listOf("https://mirror.example/data", "https://public.example/data", "https://origin.example/other"), sizeBytes = file.size, sha256 = file.sha256)
        val entry = model.copy(files = listOf(file.copy(sourceIds = listOf("data"))), sources = listOf(source)).entry()
        val plan = DownloadPlans.fromEntry(entry, mapOf("data" to "primary", "https://mirror.example/data" to "mirror"))
        assertEquals(
            listOf("primary", "mirror", null, "primary"),
            plan.artifacts
                .single()
                .sources
                .map { it.credentialRef },
        )
    }

    @Test fun catalogPlansUseKnownFactsAndRejectIncompleteTransport() {
        val file = fixture(paths = listOf("data.bin")).files.single()
        val model = fixture(paths = listOf("data.bin")).copy(files = listOf(file.copy(sourceIds = listOf("data"))), sources = listOf(ModelSource("data", "https://example.com/data.bin", "rev", sizeBytes = file.size, sha256 = file.sha256)))
        val entry = model.entry()
        val plan = DownloadPlans.fromEntry(entry)
        assertEquals(ArtifactFormat.RAW, plan.artifacts.single().format)
        assertEquals(file.sha256, plan.artifacts.single().sha256)
        failure(ErrorCode.MISSING) { DownloadPlans.fromEntry(entry.copy(manifest = model.copy(sources = model.sources.map { it.copy(sha256 = null) }))) }
        val zip = model.copy(sources = listOf(ModelSource("data", "https://example.com/data.zip", "rev", sizeBytes = 100, sha256 = "a".repeat(64), archiveRoot = "root")))
        assertEquals(
            mapOf("data.bin" to "root/data.bin"),
            DownloadPlans
                .fromEntry(zip.entry())
                .artifacts
                .single()
                .files,
        )
    }

    @Test fun userFeedRemovalCannotRemoveBundledCatalog() =
        temporary { root ->
            val registry = ModelRegistry(root)
            registry.addBundled()
            val user = CatalogManifest(publisher = "user.test", sequence = 1, models = listOf(fixture()))
            registry.update(CatalogOrigin("test", "user.test", SourceTrust.USER), CatalogCodec.encode(user))
            registry.removeUser("test")
            assertTrue(registry.query().none { it.origin.publisher == "user.test" })
            failure(ErrorCode.TRUST_VIOLATION) { registry.removeUser("bundled") }
            assertTrue(registry.query().isNotEmpty())
        }

    @Test fun blockedNetworkLeavesPersistentJobQueuedAndLocalImportStillRuns() =
        temporary { root ->
            val allowed = AtomicBoolean(false)
            val store = StandaloneStorageProvider(root.resolve("store"), StorageLimits(safetyMarginBytes = 0))
            val model = fixture(paths = listOf("data.bin"))
            val file = model.files.single()
            val path = root.resolve("input.bin").also { Files.write(it, payload) }
            DownloadEngine(root.resolve("queue"), store, DownloadPolicy(safetyMarginBytes = 0), networkAllowed = { allowed.get() }).use { engine ->
                val remote = engine.enqueue(DownloadPlan(model.entry(), listOf(DownloadArtifact("data", file.size, file.sha256, listOf(TransferSource("https://example.com/data")), mapOf(file.path to file.path)))))
                engine.start()
                Thread.sleep(250)
                assertEquals(DownloadStatus.QUEUED, engine.snapshots().single().status)
                assertEquals(0, engine.snapshots().single().attempts)
                engine.cancel(remote)
                val local = engine.enqueue(DownloadPlan(model.entry(), listOf(DownloadArtifact("data", file.size, file.sha256, listOf(DownloadSources.local(path)), mapOf(file.path to file.path)))))
                val deadline = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < deadline && engine.snapshots().find { it.id == local }!!.status != DownloadStatus.SUCCEEDED) Thread.sleep(10)
                assertEquals(DownloadStatus.SUCCEEDED, engine.snapshots().find { it.id == local }!!.status)
            }
        }
}
