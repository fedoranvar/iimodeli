package org.dom.iimodeli.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class DownloadTest {
    private val bytes = ByteArray(512 * 1024).also { java.util.Random(7).nextBytes(it) }
    private val policy = DownloadPolicy(retryBaseMillis = 10, retryMaxMillis = 40, maxAttempts = 4, allowLoopbackHttp = true, safetyMarginBytes = 0, readTimeoutMillis = 1500)

    @Test fun planSchemaIsRequiredAndVersioned() {
        val original = plan(listOf(TransferSource("https://example.com/data")))
        val encoded = DownloadPlanCodec.encode(original)
        assertEquals(original, DownloadPlanCodec.parse(encoded))
        val withoutPlanVersion = JsonObject(Json.parseToJsonElement(String(encoded)).jsonObject - "schemaVersion")
        assertFailsWith<CoreException> { DownloadPlanCodec.parse(withoutPlanVersion.toString().toByteArray()) }
        assertFailsWith<CoreException> { DownloadPlanCodec.encode(original.copy(schemaVersion = 2)) }
    }

    private fun storage(
        root: Path,
        epoch: String? = null,
    ) = StandaloneStorageProvider(root, StorageLimits(safetyMarginBytes = 0), exposureEpoch = epoch)

    private fun plan(
        sources: List<TransferSource>,
        data: ByteArray = bytes,
        version: String = "1",
    ): DownloadPlan {
        val file = ModelFile("weights.bin", data.size.toLong(), sha256(data), "weights")
        val model = fixture(version = version, paths = listOf("weights.bin")).copy(files = listOf(file))
        return DownloadPlan(model.entry(), listOf(DownloadArtifact("weights", file.size, file.sha256, sources, mapOf(file.path to file.path))))
    }

    private fun waitFor(
        engine: DownloadEngine,
        id: String,
        condition: (DownloadSnapshot) -> Boolean,
    ): DownloadSnapshot {
        val until = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < until) {
            val snapshot = engine.snapshots().single { it.id == id }
            if (condition(snapshot)) return snapshot
            Thread.sleep(10)
        }
        error("Queue did not reach expected state: ${engine.snapshots()}")
    }

    private fun terminal(
        engine: DownloadEngine,
        id: String,
    ): DownloadSnapshot = waitFor(engine, id) { it.status in setOf(DownloadStatus.SUCCEEDED, DownloadStatus.FAILED, DownloadStatus.CANCELLED) }

    private inner class Server : AutoCloseable {
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        val ranges = CopyOnWriteArrayList<Pair<String?, String?>>()
        val current = AtomicInteger()
        val maximum = AtomicInteger()
        private val executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { this.executor = this@Server.executor }

        init {
            server.createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val n = counts.computeIfAbsent(path) { AtomicInteger() }.incrementAndGet()
                val count = current.incrementAndGet()
                maximum.accumulateAndGet(count, ::maxOf)
                ranges += exchange.requestHeaders.getFirst("Range") to exchange.requestHeaders.getFirst("If-Range")
                try {
                    if (path == "/error") {
                        exchange.sendResponseHeaders(503, -1)
                        return@createContext
                    }
                    if (path == "/retry-after" && n == 1) {
                        exchange.responseHeaders.add("Retry-After", "1")
                        exchange.sendResponseHeaders(503, -1)
                        return@createContext
                    }
                    if (path == "/redirect") {
                        exchange.responseHeaders.add("Location", "/ok")
                        exchange.sendResponseHeaders(302, -1)
                        return@createContext
                    }
                    val alternate = (path in listOf("/bad", "/changed") && (path == "/bad" || n > 1)) || path == "/slow-other"
                    val body = if (alternate) bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() } else bytes
                    val cut = path in listOf("/cut", "/norange", "/changed", "/bad-range", "/range416", "/lastmod") && n == 1
                    val range = exchange.requestHeaders.getFirst("Range")
                    val offset = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                    if (path != "/lastmod") exchange.responseHeaders.add("ETag", if (alternate) "\"changed\"" else "\"stable\"")
                    exchange.responseHeaders.add("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT")
                    if (path == "/range416" && n == 2) {
                        exchange.responseHeaders.add("Content-Range", "bytes */${body.size}")
                        exchange.sendResponseHeaders(416, -1)
                        return@createContext
                    }
                    val ranged = offset > 0 && path !in listOf("/norange", "/changed")
                    if (ranged) exchange.responseHeaders.add("Content-Range", "bytes ${if (path == "/bad-range" && n == 2) 0 else offset}-${body.lastIndex}/${body.size}")
                    val start = if (ranged) offset else 0
                    exchange.sendResponseHeaders(if (ranged) 206 else 200, (body.size - start).toLong())
                    if (cut) {
                        exchange.responseBody.write(body, 0, 32768)
                        return@createContext
                    }
                    var at = start
                    while (at < body.size) {
                        val size = minOf(4096, body.size - at)
                        exchange.responseBody.write(body, at, size)
                        exchange.responseBody.flush()
                        at += size
                        if (path.startsWith("/slow")) Thread.sleep(8)
                    }
                } catch (_: Exception) {
                    // deliberate disconnect/pause
                } finally {
                    exchange.close()
                    current.decrementAndGet()
                }
            }
            server.start()
        }

        fun source(path: String) = TransferSource("http://127.0.0.1:${server.address.port}$path")

        override fun close() {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test fun rangeResumeAndLastModifiedAreBoundToPartialBytes() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                DownloadEngine(root.resolve("queue"), store, policy).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/cut"))))
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                    assertEquals(Integrity.Valid, store.verify(plan(listOf(server.source("/cut"))).entry.manifest.key))
                    assertTrue(server.ranges.any { it.first == "bytes=32768-" && it.second == "\"stable\"" })
                }
                val second = storage(root.resolve("store2"))
                DownloadEngine(root.resolve("queue2"), second, policy).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/lastmod"))))
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                    assertTrue(server.ranges.any { it.first == "bytes=32768-" && it.second == "Thu, 01 Jan 2026 00:00:00 GMT" })
                }
            }
        }

    @Test fun retryAfterDefersTheNextAttempt() =
        temporary { root ->
            Server().use { server ->
                DownloadEngine(root.resolve("queue"), storage(root.resolve("store")), policy.copy(retryMaxMillis = 2000)).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/retry-after"))))
                    engine.start()
                    val waiting = waitFor(engine, id) { it.status == DownloadStatus.RETRY_WAIT }
                    assertTrue(waiting.retryAtMillis - System.currentTimeMillis() > 700)
                    assertEquals(1, server.counts.getValue("/retry-after").get())
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                }
            }
        }

    @Test fun cancelClosesABlockedLocalInput() =
        temporary { root ->
            val entered = java.util.concurrent.CountDownLatch(1)
            val closed = java.util.concurrent.CountDownLatch(1)
            val input =
                object : InputStream() {
                    override fun read(): Int {
                        entered.countDown()
                        closed.await()
                        return -1
                    }

                    override fun close() {
                        closed.countDown()
                    }
                }
            DownloadEngine(root.resolve("queue"), storage(root.resolve("store")), policy, localFiles = DownloadLocalFiles { input }).use { engine ->
                val id = engine.enqueue(plan(listOf(TransferSource("fixture", TransferKind.LOCAL))))
                engine.start()
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                engine.cancel(id)
                assertEquals(DownloadStatus.CANCELLED, terminal(engine, id).status)
                assertEquals(0L, closed.count)
            }
        }

    @Test fun ignoredRangeAndWrongRangesRestartWithoutAppending() =
        temporary { root ->
            Server().use { server ->
                for (endpoint in listOf("/norange", "/bad-range", "/range416")) {
                    val store = storage(root.resolve(endpoint.drop(1)))
                    DownloadEngine(root.resolve("q" + endpoint.drop(1)), store, policy).use { engine ->
                        val p = plan(listOf(server.source(endpoint)))
                        val id = engine.enqueue(p)
                        engine.start()
                        assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status, endpoint)
                        assertEquals(Integrity.Valid, store.verify(p.entry.manifest.key))
                        assertTrue(server.counts.getValue(endpoint).get() >= 2)
                    }
                }
            }
        }

    @Test fun changedRemoteAndCorruptDataNeverReplaceWorkingVersion() =
        temporary { root ->
            Server().use { server ->
                for (endpoint in listOf("/changed", "/bad")) {
                    val store = storage(root.resolve(endpoint.drop(1)))
                    val old = fixture()
                    store.importLocal(old.entry(), old.streams())
                    DownloadEngine(root.resolve("q" + endpoint.drop(1)), store, policy).use { engine ->
                        val id = engine.enqueue(plan(listOf(server.source(endpoint)), version = "2"))
                        engine.start()
                        val result = terminal(engine, id)
                        assertEquals(DownloadStatus.FAILED, result.status)
                        assertEquals(DownloadError.HASH_MISMATCH, result.error)
                        assertEquals(listOf(old.key), store.installed().map { it.manifest.key })
                        assertEquals(Integrity.Valid, store.verify(old.key))
                    }
                }
            }
        }

    @Test fun retryMirrorsRedirectAndCasDedup() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                DownloadEngine(root.resolve("queue"), store, policy).use { engine ->
                    val p = plan(listOf(server.source("/error"), server.source("/redirect")))
                    val id = engine.enqueue(p)
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                    assertEquals(2, server.counts.getValue("/error").get())
                    val requests = server.counts.values.sumOf { it.get() }
                    val next =
                        p.copy(
                            entry =
                                p.entry.copy(
                                    manifest =
                                        p.entry.manifest.copy(
                                            key =
                                                p.entry.manifest.key
                                                    .copy(version = "2"),
                                        ),
                                ),
                        )
                    val second = engine.enqueue(next)
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, second).status)
                    assertEquals(requests, server.counts.values.sumOf { it.get() })
                    assertEquals(bytes.size.toLong(), store.usage().uniqueBytes)
                    assertEquals(0, Files.list(root.resolve("queue/parts")).use { it.count() })
                }
            }
        }

    @Test fun networkRestrictionStopsAndResumesPartialWithoutResettingIntent() =
        temporary { root ->
            Server().use { server ->
                val allowed =
                    java.util.concurrent.atomic
                        .AtomicBoolean(true)
                DownloadEngine(root.resolve("queue"), storage(root.resolve("store")), policy, networkAllowed = { allowed.get() }).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/slow"))))
                    engine.start()
                    waitFor(engine, id) { it.downloadedBytes > 0 }
                    allowed.set(false)
                    val queued = waitFor(engine, id) { it.status == DownloadStatus.QUEUED }
                    assertTrue(queued.downloadedBytes > 0)
                    Thread.sleep(250)
                    assertEquals(queued.attempts, engine.snapshots().single().attempts)
                    allowed.set(true)
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                    assertTrue(server.ranges.any { it.first != null })
                }
            }
        }

    @Test fun pauseResumeCancelAndConfiguredConcurrency() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                DownloadEngine(root.resolve("queue"), store, policy.copy(parallelism = 1)).use { engine ->
                    val a = engine.enqueue(plan(listOf(server.source("/slow-a"))))
                    val b = engine.enqueue(plan(listOf(server.source("/slow-b")), version = "2"))
                    engine.start()
                    waitFor(engine, a) { it.downloadedBytes > 0 }
                    engine.pause(a)
                    waitFor(engine, a) { it.status == DownloadStatus.PAUSED }
                    engine.cancel(b)
                    waitFor(engine, b) { it.status == DownloadStatus.CANCELLED }
                    engine.resume(a)
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, a).status)
                    assertTrue(server.ranges.any { it.first != null })
                    engine.setParallelism(2)
                }
            }
        }

    @Test fun twoWorkersTransferIndependentModelsConcurrently() =
        temporary { root ->
            Server().use { server ->
                DownloadEngine(root.resolve("queue"), storage(root.resolve("store")), policy).use { engine ->
                    val a = engine.enqueue(plan(listOf(server.source("/slow-a"))))
                    val b = engine.enqueue(plan(listOf(server.source("/slow-other")), data = bytes.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }, version = "2"))
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, a).status)
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, b).status)
                    assertEquals(2, server.maximum.get())
                }
            }
        }

    @Test fun overlappingDownloadsWaitForCasInsteadOfFetchingAgain() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                DownloadEngine(root.resolve("queue"), store, policy).use { engine ->
                    val a = engine.enqueue(plan(listOf(server.source("/slow-a"))))
                    val b = engine.enqueue(plan(listOf(server.source("/slow-b")), version = "2"))
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, a).status)
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, b).status)
                    assertEquals(1, server.counts.values.sumOf { it.get() })
                    assertEquals(2, store.installed().size)
                    assertEquals(bytes.size.toLong(), store.usage().uniqueBytes)
                }
            }
        }

    @Test fun queueRecoveryUsesActualLengthAndPreventsMultipleOwners() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                val queue = root.resolve("queue")
                val p = plan(listOf(server.source("/ok")))
                val id =
                    DownloadEngine(queue, store, policy).use { engine ->
                        failure(ErrorCode.BUSY) { DownloadEngine(queue, store, policy) }
                        engine.enqueue(p)
                    }
                Files.write(queue.resolve("parts/$id.weights.part"), bytes.copyOfRange(0, 65536))
                AtomicDirectory(queue).let { disk ->
                    disk.locked {
                        disk.write("queue.json", Wire.encode(DownloadQueue(jobs = listOf(QueueJob(id, p, null, DownloadStatus.RUNNING, artifacts = listOf(ArtifactProgress(etag = "\"stable\"")))))))
                    }
                }
                DownloadEngine(queue, store, policy).use { engine ->
                    assertEquals(DownloadStatus.QUEUED, engine.snapshots().single().status)
                    engine.start()
                    assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                    assertTrue(server.ranges.any { it.first == "bytes=65536-" })
                }
                Files.write(queue.resolve("queue.json"), "{}".toByteArray())
                failure(ErrorCode.CORRUPT_METADATA) { DownloadEngine(queue, store, policy) }
            }
        }

    @Test fun noSpaceAndCancellationCleanOnlyOwnTemporaryFiles() =
        temporary { root ->
            Server().use { server ->
                val store = storage(root.resolve("store"))
                DownloadEngine(root.resolve("queue"), store, policy, usableBytes = { 0 }).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/ok"))))
                    engine.start()
                    assertEquals(DownloadError.NO_SPACE, terminal(engine, id).error)
                    assertTrue(server.counts.isEmpty())
                    assertTrue(store.installed().isEmpty())
                }
                DownloadEngine(root.resolve("queue2"), store, policy).use { engine ->
                    val id = engine.enqueue(plan(listOf(server.source("/slow"))))
                    engine.start()
                    waitFor(engine, id) { it.downloadedBytes > 0 }
                    engine.cancel(id)
                    assertEquals(DownloadStatus.CANCELLED, terminal(engine, id).status)
                }
                assertEquals(0, Files.list(root.resolve("queue2/parts")).use { it.count() })
                assertTrue(store.installed().isEmpty())
            }
        }

    private fun zip(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream()
            .also { out ->
                ZipOutputStream(out).use { writer ->
                    entries.forEach { (name, data) ->
                        writer.putNextEntry(ZipEntry(name))
                        writer.write(data)
                        writer.closeEntry()
                    }
                }
            }.toByteArray()

    private fun zipPlan(
        root: Path,
        archive: ByteArray,
        fileBytes: ByteArray = bytes,
        names: List<String> = listOf("a/model.bin", "a/tokens.txt"),
    ): DownloadPlan {
        val archivePath = root.resolve("fixture.zip")
        Files.write(archivePath, archive)
        val model = fixture(paths = listOf("model.bin", "tokens.txt")).copy(files = listOf("model.bin", "tokens.txt").map { ModelFile(it, fileBytes.size.toLong(), sha256(fileBytes), "weights") })
        return DownloadPlan(model.entry(), listOf(DownloadArtifact("archive", archive.size.toLong(), sha256(archive), listOf(DownloadSources.local(archivePath)), model.files.mapIndexed { i, file -> file.path to names[i] }.toMap(), ArtifactFormat.ZIP)))
    }

    @Test fun localZipMultiFileInstallIsAtomicAndDeduplicated() =
        temporary { root ->
            val store = storage(root.resolve("store"))
            val p = zipPlan(root, zip(mapOf("a/model.bin" to bytes, "a/tokens.txt" to bytes)))
            DownloadEngine(root.resolve("queue"), store, policy).use { engine ->
                val id = engine.enqueue(p)
                engine.start()
                assertEquals(DownloadStatus.SUCCEEDED, terminal(engine, id).status)
                assertEquals(Integrity.Valid, store.verify(p.entry.manifest.key))
                assertEquals(bytes.size.toLong(), store.usage().uniqueBytes)
                assertEquals(bytes.size.toLong() * 2, store.usage().referencedBytes)
            }
            assertEquals(0, Files.list(root.resolve("queue/unpack")).use { it.count() })
        }

    @Test fun traversalSymlinksUnexpectedEntriesAndZipBombsAreRejected() =
        temporary { root ->
            val normal = zip(mapOf("a/model.bin" to bytes, "a/tokens.txt" to bytes))
            val link = normal.copyOf()
            val buf = ByteBuffer.wrap(link).order(ByteOrder.LITTLE_ENDIAN)
            val start = (0 until link.size - 46).first { buf.getInt(it) == 0x02014b50 }
            buf.putInt(start + 38, 0xa1ff shl 16)
            val badCases =
                listOf(
                    zip(mapOf("a/model.bin" to bytes, "a/tokens.txt" to bytes, "../escape" to payload)) to bytes,
                    zip(mapOf("a/model.bin" to bytes, "a/tokens.txt" to bytes, "extra" to payload)) to bytes,
                    link to bytes,
                    zip(mapOf("a/model.bin" to ByteArray(1024 * 1024), "a/tokens.txt" to ByteArray(1024 * 1024))) to ByteArray(1024 * 1024),
                )
            for ((i, pair) in badCases.withIndex()) {
                val folder = root.resolve("c$i")
                Files.createDirectories(folder)
                val store = storage(folder.resolve("store"))
                val p = zipPlan(folder, pair.first, pair.second)
                DownloadEngine(folder.resolve("queue"), store, policy).use { engine ->
                    val id = engine.enqueue(p)
                    engine.start()
                    val result = terminal(engine, id)
                    assertEquals(DownloadStatus.FAILED, result.status)
                    assertEquals(DownloadError.UNSAFE_ARCHIVE, result.error)
                    assertTrue(store.installed().isEmpty())
                }
            }
            assertFalse(Files.exists(root.resolve("escape")))
        }

    @Test fun explicitGcRetainsCurrentEpochAndUnknownFdExposures() =
        temporary { root ->
            val store = storage(root.resolve("store"), "boot-a")
            val model = fixture()
            store.importLocal(model.entry(), model.streams())
            val handle = store.open(model.key, "weights/model.onnx")
            store.forget(model.key)
            assertEquals(0, store.collectUnused().deletedBlobs)
            assertEquals(payload.size.toLong(), store.collectUnused().retainedExposedBytes)
            assertEquals(payload.size, handle.channel.read(ByteBuffer.allocate(payload.size)))
            handle.close()
            assertEquals(0, store.collectUnused().deletedBlobs)
            val afterBoot = storage(root.resolve("store"), "boot-b")
            assertEquals(1, afterBoot.collectUnused().deletedBlobs)
            val never = fixture(version = "3")
            afterBoot.importLocal(never.entry(), never.streams())
            afterBoot.forget(never.key)
            assertEquals(1, afterBoot.collectUnused().deletedBlobs)
        }

    @Test fun legacyAndCorruptExposureMetadataFailConservatively() =
        temporary { root ->
            val folder = root.resolve("store")
            val s = storage(folder)
            val model = fixture()
            s.importLocal(model.entry(), model.streams())
            s.forget(model.key)
            Files.delete(folder.resolve("exposure.json")) // simulate pre-Stage3 store
            val migrated = storage(folder)
            assertEquals(0, migrated.collectUnused().deletedBlobs)
            Files.write(folder.resolve("exposure.json"), "{}".toByteArray())
            failure(ErrorCode.CORRUPT_METADATA) { migrated.collectUnused() }
            assertTrue(Files.exists(folder.resolve("blobs/${sha256(payload)}")))
        }

    @Test fun credentialsNeverFollowCrossOriginRedirectAndPublicSourcesNeedNoToken() {
        val requests = mutableListOf<okhttp3.Request>()
        val mock =
            okhttp3.OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests += request
                    val response =
                        okhttp3.Response
                            .Builder()
                            .request(request)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(if (requests.size == 1) 302 else 200)
                            .message("fixture")
                            .body(payload.toResponseBody())
                    if (requests.size == 1) response.header("Location", "https://cdn.example/weights")
                    response.build()
                }.build()
        DownloadHttp(
            policy,
            DownloadCredentials { reference, domain ->
                assertEquals("hf", reference)
                assertEquals("https://huggingface.co:443", domain)
                "fake-fixture-token"
            },
            mock,
        ).use { client ->
            client.open(TransferSource("https://huggingface.co/a", credentialRef = "hf"), 0, null) { }.use { assertEquals(200, it.code) }
            assertEquals("Bearer fake-fixture-token", requests[0].header("Authorization"))
            assertNull(requests[1].header("Authorization"))
            client.open(TransferSource("https://public.example/file"), 0, null) { }.close()
            assertNull(requests.last().header("Authorization"))
        }
        failure(ErrorCode.TRUST_VIOLATION) { DownloadPlanCodec.validate(plan(listOf(TransferSource("https://example.org/a?token=forbidden")))) }
        assertTrue(DownloadSources.huggingFace("org/repo", "abc123", "nested/model.onnx").location.contains("/resolve/abc123/nested/model.onnx"))
        assertTrue(DownloadSources.githubRelease("org", "repo", "tag 1", "file.zip").location.contains("tag%201"))
    }
}
