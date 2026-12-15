package org.dom.iimodeli.core

import java.nio.file.Files
import kotlin.test.*

class CatalogTest {
    private val origin = CatalogOrigin("test", "user.test", SourceTrust.USER)

    private fun feed(
        sequence: Long = 1,
        models: List<ModelManifest> = listOf(fixture()),
    ) = CatalogManifest(publisher = "user.test", sequence = sequence, models = models)

    @Test fun updateOfflineSearchFiltersAndVersions() =
        temporary { root ->
            val registry = ModelRegistry(root)
            val models = listOf(fixture(version = "2", order = 2), fixture(version = "10", order = 10), fixture("tts", "next", 11))
            registry.update(origin, CatalogCodec.encode(feed(models = models)))
            val reopened = ModelRegistry(root)
            assertEquals(
                3,
                reopened
                    .query(
                        ModelQuery(
                            text = "мОдЕлЬ",
                            language = "ru",
                            runtimeId = "test-runtime",
                            license = "LicenseRef-Test",
                            format = "onnx",
                            family = "any-family",
                            publisher = "user.test",
                        ),
                    ).size,
            )
            assertEquals(2, reopened.query(ModelQuery(category = "stt", sort = CatalogSort.SIZE_ASC)).size)
            assertTrue(reopened.query(ModelQuery(language = "en")).isEmpty())
            assertEquals(listOf("next", "10", "2"), reopened.versions("user.test", "fixture").map { it.manifest.key.version })
            assertEquals(models.first(), reopened.find(models.first().key)?.manifest)
            assertNull(reopened.find(models.first().key.copy(version = "missing")))
            assertEquals(feed(models = models), CatalogCodec.parse(CatalogCodec.encode(feed(models = models))))
        }

    @Test fun lastGoodAtomicFeedAndRollback() =
        temporary { root ->
            val r = ModelRegistry(root)
            val first = feed(2)
            r.update(origin, CatalogCodec.encode(first))
            r.update(origin, CatalogCodec.encode(first))
            failure(ErrorCode.ROLLBACK) { r.update(origin, CatalogCodec.encode(feed(1))) }
            failure(ErrorCode.CONFLICT) { r.update(origin, CatalogCodec.encode(feed(2, listOf(fixture(version = "x"))))) }
            failure(ErrorCode.INVALID_MANIFEST) { r.update(origin, "broken".toByteArray()) }
            Files.writeString(root.resolve("catalogs.json.pending"), "partial interrupted update")
            assertEquals(listOf(fixture()), ModelRegistry(root).query().map { it.manifest })
            r.update(origin, CatalogCodec.encode(feed(3, listOf(fixture(version = "x")))))
            assertEquals(
                "x",
                ModelRegistry(root)
                    .query()
                    .single()
                    .manifest.key.version,
            )
        }

    @Test fun trustAndDuplicates() =
        temporary { root ->
            val r = ModelRegistry(root)
            r.addBundled()
            assertEquals(setOf("stt", "tts"), r.query().map { it.manifest.category }.toSet())
            val bundled = r.query().first().manifest
            failure(ErrorCode.TRUST_VIOLATION) {
                r.update(
                    CatalogOrigin("evil", "org.dom", SourceTrust.USER),
                    CatalogCodec.encode(CatalogManifest(publisher = "org.dom", sequence = 99, models = listOf(bundled))),
                )
            }
            r.update(origin, CatalogCodec.encode(feed()))
            failure(ErrorCode.TRUST_VIOLATION) { r.update(origin.copy(trust = SourceTrust.BUNDLED), CatalogCodec.encode(feed(2))) }
            failure(ErrorCode.TRUST_VIOLATION) { r.update(origin.copy(id = "other"), CatalogCodec.encode(feed(2))) }
            failure(ErrorCode.DUPLICATE) { CatalogCodec.encode(feed(models = listOf(fixture(), fixture()))) }
            failure(ErrorCode.SCHEMA_UNSUPPORTED) { CatalogCodec.encode(feed().copy(schemaVersion = 2)) }
            failure(ErrorCode.TRUST_VIOLATION) { CatalogCodec.encode(feed().copy(publisher = "different")) }
            Files.writeString(root.resolve("catalogs.json"), "corrupt")
            failure(ErrorCode.CORRUPT_METADATA) { r.query() }
        }

    @Test fun compatibilityIsExactAndNotAProbe() {
        val m = fixture()
        val cap = RuntimeCapability("test-runtime", "1.0", "test-adapter", setOf(StorageMode.STANDALONE, StorageMode.SHARED))
        assertIs<Compatibility.Eligible>(ModelCompatibility.check(m, cap, StorageMode.STANDALONE))
        assertEquals(Compatibility.Incompatible(Compatibility.Reason.STORAGE_MODE), ModelCompatibility.check(m, cap, StorageMode.SHARED))
        assertEquals(Compatibility.Incompatible(Compatibility.Reason.VERSION), ModelCompatibility.check(m, cap.copy(version = "1.1"), StorageMode.STANDALONE))
        assertEquals(Compatibility.Incompatible(Compatibility.Reason.ADAPTER), ModelCompatibility.check(m, cap.copy(adapterId = "other"), StorageMode.STANDALONE))
        assertEquals(Compatibility.Incompatible(Compatibility.Reason.RUNTIME), ModelCompatibility.check(m, cap.copy(runtimeId = "unknown"), StorageMode.STANDALONE))
        assertEquals(Compatibility.Unknown, ModelCompatibility.check(m.copy(runtimes = emptyList()), cap, StorageMode.STANDALONE))
    }

    @Test fun slovoPathCapabilityDoesNotPromoteSharedAndKeepsPinnedWeightIdentity() =
        temporary { root ->
            val registry = ModelRegistry(root)
            registry.addBundled()
            val model = registry.query(ModelQuery(category = "stt")).single().manifest
            val cap = RuntimeCapability("sherpa-onnx", "2.0.4", "slovo-gigaam-path", setOf(StorageMode.STANDALONE))
            assertIs<Compatibility.Eligible>(ModelCompatibility.check(model, cap, StorageMode.STANDALONE))
            assertEquals(Compatibility.Incompatible(Compatibility.Reason.STORAGE_MODE), ModelCompatibility.check(model, cap, StorageMode.SHARED))
            assertEquals(224893661L, model.files.single { it.path == "model.int8.onnx" }.size)
            assertEquals("d5fea8df94263c285e54b21e5774b707c707192d3bdbeffd7b1eb07fb6743b35", model.files.single { it.path == "model.int8.onnx" }.sha256)
        }

    @Test fun bundledEvidenceDoesNotClaimSharedSherpaOrLlama() =
        temporary { root ->
            val registry = ModelRegistry(root)
            registry.addBundled()
            registry.query().forEach { entry ->
                assertFalse(entry.manifest.runtimes.any { StorageMode.SHARED in it.modes && it.runtimeId in setOf("sherpa-onnx", "llama.cpp") })
                assertEquals(Availability.INSTALLABLE, entry.manifest.availability)
            }
        }
}
