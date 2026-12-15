package org.dom.iimodeli.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.NonWritableChannelException
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import kotlin.test.*

class StorageTest {
    private fun store(root: java.nio.file.Path) = StandaloneStorageProvider(root, StorageLimits(safetyMarginBytes = 0))

    @Test fun platformBridgeChecksHashBeforeCallbackAndHoldsLock() =
        temporary { root ->
            val storage = store(root)
            val model = fixture()
            storage.importLocal(model.entry(), model.streams())
            val other = store(root)
            storage.withVerifiedFile(model.key, "weights/model.onnx") { path ->
                assertContentEquals(payload, Files.readAllBytes(path))
                failure(ErrorCode.BUSY) { other.forget(model.key) }
            }
            Files.write(root.resolve("blobs/${sha256(payload)}"), payload.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() })
            var invoked = false
            failure(ErrorCode.HASH_MISMATCH) {
                storage.withVerifiedFile(model.key, "weights/model.onnx") { invoked = true }
            }
            assertFalse(invoked)
        }

    @Test fun standaloneImportReadVerifyDedupAndOfflineReopen() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            assertEquals(StorageMode.STANDALONE, s.mode)
            assertTrue(s.installed().isEmpty())
            val imported = s.importLocal(m.entry(), m.streams())
            assertEquals(InstalledState.VERIFIED_AT_IMPORT, imported.state)
            assertEquals(sha256(ManifestCodec.encode(m)), imported.manifestSha256)
            assertEquals(Integrity.Valid, s.verify(m.key))
            s.open(m.key, "weights/model.onnx").use { handle ->
                val bytes = ByteBuffer.allocate(payload.size)
                assertEquals(payload.size, handle.channel.read(bytes))
                assertContentEquals(payload, bytes.array())
                assertFailsWith<NonWritableChannelException> { handle.channel.write(ByteBuffer.wrap(payload)) }
            }
            val next = m.copy(key = m.key.copy(version = "2"), versionOrder = 2)
            s.importLocal(next.entry(), next.files.associate { it.path to { error("deduplicated blob should not be read") } })
            val reopened = store(root)
            assertEquals(2, reopened.installed().size)
            val size = payload.size.toLong()
            assertEquals(SpaceUsage(size * 4, size, 0, 0), reopened.usage())
            reopened.forget(m.key)
            assertEquals(SpaceUsage(size * 2, size, 0, 0), reopened.usage())
            reopened.open(next.key, "tokens.txt").use { handle ->
                reopened.forget(next.key)
                assertEquals(SpaceUsage(0, 0, size, 0), reopened.usage())
                assertEquals(payload.size, handle.channel.read(ByteBuffer.allocate(payload.size)))
                handle.close()
                handle.close()
            }
            assertEquals(payload.size.toLong(), Files.size(root.resolve("blobs/${sha256(payload)}")))
        }

    @Test fun sizeAndHashErrorsNeverPublish() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            listOf(payload.dropLast(1).toByteArray(), payload + byteArrayOf(1)).forEach { wrong ->
                failure(ErrorCode.SIZE_MISMATCH) { s.importLocal(m.entry(), m.files.associate { it.path to { ByteArrayInputStream(wrong) } }) }
                assertTrue(s.installed().isEmpty())
                assertEquals(0, s.usage().stagingBytes)
            }
            failure(ErrorCode.HASH_MISMATCH) {
                s.importLocal(m.entry(), m.files.associate { it.path to { ByteArrayInputStream(ByteArray(payload.size)) } })
            }
            assertTrue(s.installed().isEmpty())
            failure(ErrorCode.MISSING) { s.importLocal(m.entry(), emptyMap()) }
            failure(ErrorCode.INVALID_MANIFEST) { s.importLocal(m.copy(availability = Availability.METADATA_ONLY).entry(), m.streams()) }
            failure(ErrorCode.TRUST_VIOLATION) { s.importLocal(m.entry().copy(origin = CatalogOrigin("x", "org.dom", SourceTrust.BUNDLED)), m.streams()) }
        }

    @Test fun spaceCancellationAndIoFailure() =
        temporary { root ->
            val m = fixture()
            val quota = StandaloneStorageProvider(root, StorageLimits(quotaBytes = 1, safetyMarginBytes = 0))
            failure(ErrorCode.NO_SPACE) { quota.importLocal(m.entry(), m.streams()) }
            val noDisk = StandaloneStorageProvider(root, StorageLimits(safetyMarginBytes = 100), usableBytes = { 0 })
            failure(ErrorCode.NO_SPACE) { noDisk.importLocal(m.entry(), m.streams()) }
            val s = store(root)
            failure(ErrorCode.CANCELLED) { s.importLocal(m.entry(), m.streams(), cancelled = { true }) }
            val broken: () -> InputStream = {
                object : InputStream() {
                    override fun read(): Int = throw IOException("fixture")
                }
            }
            failure(ErrorCode.STORAGE_IO) { s.importLocal(m.entry(), m.files.associate { it.path to broken }) }
            assertTrue(s.installed().isEmpty())
            assertEquals(0, s.usage().stagingBytes)
        }

    @Test fun midStreamCancellationAndOverlongStreamAreBounded() =
        temporary { root ->
            val s = store(root)
            val data = ByteArray(150_000) { 1 }
            val m = fixture(paths = listOf("large.bin")).let { it.copy(files = listOf(it.files.single().copy(size = data.size.toLong(), sha256 = sha256(data)))) }
            var reads = 0
            val source =
                object : ByteArrayInputStream(data) {
                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        reads++
                        return super.read(b, off, len)
                    }
                }
            failure(ErrorCode.CANCELLED) { s.importLocal(m.entry(), mapOf("large.bin" to { source }), cancelled = { reads >= 1 }) }
            assertTrue(s.installed().isEmpty())
            assertEquals(0, s.usage().stagingBytes)
            var bytesRead = 0
            val endless =
                object : InputStream() {
                    override fun read(): Int {
                        bytesRead++
                        return 0
                    }
                }
            val small = fixture(paths = listOf("small.bin"))
            failure(ErrorCode.SIZE_MISMATCH) { s.importLocal(small.entry(), mapOf("small.bin" to { endless })) }
            assertEquals(payload.size + 1, bytesRead)
        }

    @Test fun recoveryRetainsCommittedVersionAndOrphans() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            s.importLocal(m.entry(), m.streams())
            val orphan = "orphan".toByteArray()
            Files.write(root.resolve("blobs/${sha256(orphan)}"), orphan)
            Files.writeString(root.resolve("staging/${UUID.randomUUID()}.part"), "interrupted")
            Files.writeString(root.resolve("installed.json.pending"), "partial metadata")
            val reopened = store(root)
            assertEquals(listOf(m), reopened.installed().map { it.manifest })
            assertEquals(orphan.size.toLong(), reopened.usage().orphanBytes)
            assertEquals(0, reopened.usage().stagingBytes)
            assertFalse(Files.exists(root.resolve("installed.json.pending")))
            assertEquals(Integrity.Valid, reopened.verify(m.key))
            reopened.recover()
            assertEquals(orphan.size.toLong(), reopened.usage().orphanBytes)
        }

    @Test fun importFailureAfterBlobPublishKeepsOldMetadata() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            s.importLocal(m.entry(), m.streams())
            val data = "new content".toByteArray()
            val next =
                m.copy(
                    key = m.key.copy(version = "2"),
                    files =
                        listOf(
                            ModelFile("a", data.size.toLong(), sha256(data), "weights"),
                            ModelFile("b", 3, sha256(byteArrayOf(1, 2, 3)), "weights"),
                        ),
                )
            failure(ErrorCode.SIZE_MISMATCH) {
                s.importLocal(next.entry(), mapOf("a" to { ByteArrayInputStream(data) }, "b" to { ByteArrayInputStream(byteArrayOf(1)) }))
            }
            assertEquals(listOf(m), store(root).installed().map { it.manifest })
            assertEquals(data.size.toLong(), s.usage().orphanBytes)
            assertEquals(Integrity.Valid, s.verify(m.key))
        }

    @Test fun corruptionAndMissingAreExplicit() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            s.importLocal(m.entry(), m.streams())
            failure(ErrorCode.CONFLICT) { s.importLocal(m.entry(), m.streams()) }
            failure(ErrorCode.MISSING) { s.open(m.key, "unknown") }
            failure(ErrorCode.MISSING) { s.verify(m.key.copy(version = "missing")) }
            failure(ErrorCode.UNSAFE_PATH) { s.open(m.key, "../escape") }
            val blob = root.resolve("blobs/${sha256(payload)}")
            Files.write(blob, ByteArray(payload.size))
            assertEquals(Integrity.Invalid(ErrorCode.HASH_MISMATCH, m.files.first().path), s.verify(m.key))
            failure(ErrorCode.HASH_MISMATCH) { s.open(m.key, m.files.first().path) }
            val next = m.copy(key = m.key.copy(version = "2"))
            failure(ErrorCode.HASH_MISMATCH) { s.importLocal(next.entry(), next.streams()) }
            Files.write(blob, byteArrayOf(1))
            assertEquals(Integrity.Invalid(ErrorCode.SIZE_MISMATCH, m.files.first().path), s.verify(m.key))
            Files.delete(blob)
            assertEquals(Integrity.Invalid(ErrorCode.MISSING, m.files.first().path), s.verify(m.key))
            Files.writeString(root.resolve("installed.json"), "broken")
            failure(ErrorCode.CORRUPT_METADATA) { s.installed() }
            failure(ErrorCode.CORRUPT_METADATA) { store(root) }
        }

    @Test fun symlinksAndStoreLock() =
        temporary { root ->
            val s = store(root.resolve("store"))
            val m = fixture()
            val link = root.resolve("link")
            Files.createSymbolicLink(link, root.resolve("store"))
            failure(ErrorCode.UNSAFE_PATH) { store(link) }
            failure(ErrorCode.UNSAFE_PATH) { store(link.resolve("must-not-be-created")) }
            assertFalse(Files.exists(root.resolve("store/must-not-be-created")))
            FileChannel.open(root.resolve("store/store.lock"), WRITE).use { ch ->
                ch.lock().use { failure(ErrorCode.BUSY) { s.installed() } }
            }
            val outside = root.resolve("outside")
            Files.write(outside, payload)
            Files.createSymbolicLink(root.resolve("store/blobs/${sha256(payload)}"), outside)
            failure(ErrorCode.UNSAFE_PATH) { s.importLocal(m.entry(), m.streams()) }
            assertContentEquals(payload, Files.readAllBytes(outside))
            Files.delete(root.resolve("store/blobs/${sha256(payload)}"))
            Files.createSymbolicLink(root.resolve("store/staging/${UUID.randomUUID()}.part"), outside)
            failure(ErrorCode.UNSAFE_PATH) { s.recover() }
            assertTrue(Files.exists(outside))
        }

    @Test fun installedMetadataCannotSilentlyChangeManifest() =
        temporary { root ->
            val s = store(root)
            val m = fixture()
            s.importLocal(m.entry(), m.streams())
            val path = root.resolve("installed.json")
            Files.writeString(path, Files.readString(path).replace("Модель", "Подмена"))
            failure(ErrorCode.CORRUPT_METADATA) { s.installed() }
        }
}
