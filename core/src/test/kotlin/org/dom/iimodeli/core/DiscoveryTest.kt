package org.dom.iimodeli.core

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class DiscoveryTest {
    private val commit = "a".repeat(40)
    private val hash = "b".repeat(64)

    private fun cached(
        root: Path,
        url: String,
        body: String,
        next: String? = null,
        binary: Boolean = false,
    ) {
        val directory = AtomicDirectory(root)
        val key = sha256((url + "\n" + if (binary) "\nbinary" else "").toByteArray()) + ".json"
        directory.locked { directory.write(key, Wire.encode(DiscoveryReply(body, next, System.currentTimeMillis()))) }
    }

    private fun model() = DiscoveredModel("huggingface", "author/model", "author", null, commit, "llm", emptyList(), emptyList(), null, null, null, null)

    private fun tree(
        path: String = "model.Q4_K_M.gguf",
        size: Long = 64,
    ) = """[{"type":"file","path":"$path","size":$size,"oid":"${"c".repeat(40)}","lfs":{"oid":"$hash","size":$size,"pointerSize":128}}]"""

    @Test fun unknownMetadataStaysUnknownAndTreeUsesImmutableCommit() =
        temporary { root ->
            cached(root, "https://huggingface.co/api/models/author/model/revision/main?blobs=true", """{"id":"author/model","sha":"$commit","tags":["gguf"],"siblings":[{"rfilename":"model.Q4_K_M.gguf"}]}""")
            cached(root, "https://huggingface.co/api/models/author/model/tree/$commit?recursive=true&limit=100", tree())
            HuggingFaceDiscovery(root).use { provider ->
                val repo = provider.repository("author/model").items.single()
                assertNull(repo.model.likes)
                assertNull(repo.model.license)
                assertNull(repo.model.sizeBytes)
                assertEquals("Q4_K_M", repo.model.quantizations.single())
                val file = provider.files("author/model", commit).items.single()
                assertEquals(hash, file.sha256)
                assertEquals(
                    "q4_k_m",
                    provider
                        .plan(repo, listOf(file), "llm")
                        .entry.manifest.quantization,
                )
                assertEquals(DiscoveryCompatibility.UNKNOWN, DiscoveryCompatibilityCheck.assess(repo, listOf(file)).state)
                assertFailsWith<IllegalArgumentException> { provider.files("author/model", "main") }
            }
        }

    @Test fun selectedMultiFilePlanRetainsHashesUserTrustAndSelectionIdentity() =
        temporary { root ->
            cached(root, "https://huggingface.co/api/models/author/model/tree/$commit?recursive=true&limit=100", """[{"type":"file","path":"model.onnx","size":64,"lfs":{"oid":"$hash"}},{"type":"file","path":"tokenizer.json","size":64,"lfs":{"oid":"${"d".repeat(64)}"}}]""")
            HuggingFaceDiscovery(root).use { provider ->
                val repo = DiscoveryRepository(model(), commit)
                val files = provider.files("author/model", commit).items
                val plan = provider.plan(repo, files, "llm")
                assertEquals(SourceTrust.USER, plan.entry.origin.trust)
                assertEquals(listOf("und"), plan.entry.manifest.languages)
                assertEquals(2, plan.artifacts.size)
                assertTrue(
                    plan.artifacts.all {
                        it.sources
                            .single()
                            .location
                            .contains("/resolve/$commit/")
                    },
                )
                assertNotEquals(
                    plan.entry.manifest.key,
                    provider
                        .plan(repo, files.take(1), "llm")
                        .entry.manifest.key,
                )
                assertEquals(plan, DownloadPlanCodec.parse(DownloadPlanCodec.encode(plan)))
                assertFails { provider.plan(repo, listOf(files.first().copy(path = "injected.onnx")), "llm") }
            }
        }

    @Test fun gitBinaryBytesAreHashedAndNeverConfusedWithSha256() =
        temporary { root ->
            val bytes = byteArrayOf(0, -1, 12, 42)
            val git = MessageDigest.getInstance("SHA-1").digest("blob 4\u0000".toByteArray() + bytes).joinToString("") { "%02x".format(it) }
            cached(root, "https://huggingface.co/api/models/author/model/tree/$commit?recursive=true&limit=100", """[{"type":"file","path":"weights.bin","size":4,"oid":"$git"}]""")
            cached(root, "https://huggingface.co/author/model/raw/$commit/weights.bin", Base64.getEncoder().encodeToString(bytes), binary = true)
            HuggingFaceDiscovery(root).use { provider ->
                val files = provider.files("author/model", commit).items
                assertNull(files.single().sha256)
                assertEquals(
                    sha256(bytes),
                    provider
                        .plan(DiscoveryRepository(model(), commit), files, "llm")
                        .artifacts
                        .single()
                        .sha256,
                )
            }
        }

    @Test fun largeUnknownChecksumFailsBeforeFetchingWeightsAndUnsafePathsFail() =
        temporary { root ->
            cached(root, "https://huggingface.co/api/models/author/model/tree/$commit?recursive=true&limit=100", """[{"type":"file","path":"large.bin","size":5000000,"oid":"${"c".repeat(40)}"},{"type":"file","path":"../escape","size":1,"lfs":{"oid":"$hash"}}]""")
            HuggingFaceDiscovery(root).use { provider ->
                val files = provider.files("author/model", commit).items
                assertFailsWith<IllegalArgumentException> { provider.plan(DiscoveryRepository(model(), commit), files.take(1), "llm") }
                failure(ErrorCode.UNSAFE_PATH) { provider.plan(DiscoveryRepository(model(), commit), files.takeLast(1), "llm") }
            }
        }

    @Test fun compatibilityRequiresCallerEvidenceAndExactFileSet() {
        val repo = DiscoveryRepository(model(), commit, listOf("BertModel"))
        val file = DiscoveryFile("model.onnx", 64, hash, null, "onnx", null)
        assertEquals(DiscoveryCompatibility.UNKNOWN, DiscoveryCompatibilityCheck.assess(repo, listOf(file)).state)
        val runtime = DiscoveryRuntime(setOf("onnx"), setOf("BertModel"), "consumer adapter")
        assertEquals(DiscoveryCompatibility.POTENTIAL, DiscoveryCompatibilityCheck.assess(repo, listOf(file), runtime).state)
        assertEquals(DiscoveryCompatibility.INCOMPATIBLE, DiscoveryCompatibilityCheck.assess(repo, listOf(file), runtime.copy(architectures = setOf("Other"))).state)
        val proof = DiscoveryVerification(repo.model.repo, commit, mapOf(file.path to hash), "isolated consumer load")
        assertEquals(DiscoveryCompatibility.VERIFIED, DiscoveryCompatibilityCheck.assess(repo, listOf(file), verification = proof).state)
        assertEquals(DiscoveryCompatibility.UNKNOWN, DiscoveryCompatibilityCheck.assess(repo.copy(commit = "d".repeat(40)), listOf(file), verification = proof).state)
    }

    @Test fun importsAndPaginationRejectForeignOriginsAndCredentials() =
        temporary { root ->
            HuggingFaceDiscovery(root, "https://mirror.example").use { provider ->
                assertEquals(DiscoveryImport("author/model", commit, "onnx/model.onnx"), provider.importUrl("https://huggingface.co/author/model/resolve/$commit/onnx/model.onnx"))
                assertEquals(DiscoveryImport("author/model"), provider.importUrl("https://mirror.example/author/model"))
                listOf("http://huggingface.co/a/b", "https://evil.example/a/b", "https://huggingface.co/a/b?token=secret", "https://user:secret@huggingface.co/a/b", "https://huggingface.co/a/b/resolve/main/%2e%2e/x").forEach { assertFails { provider.importUrl(it) } }
                assertFails { provider.search(DiscoveryQuery(), "https://evil.example/api/models") }
                assertFails { provider.files("author/model", commit, "https://mirror.example/other") }
            }
        }

    @Test fun rateLimitBackoffAndStaleCachePreserveLastGoodWithoutRepeatingRequests() =
        temporary { root ->
            val count = AtomicInteger()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            count.incrementAndGet()
                            Response
                                .Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(429)
                                .message("rate limit")
                                .header("Retry-After", "123")
                                .body("do not persist body".toResponseBody())
                                .build()
                        },
                    ).build()
            DiscoveryHttp(root, "https://hub.example", null, DownloadCredentials { _, _ -> null }, client).use { http ->
                assertEquals(123, assertFailsWith<DiscoveryException> { http.get("https://hub.example/api/models") }.retryAfterSeconds)
                assertEquals("RATE_LIMIT", assertFailsWith<DiscoveryException> { http.get("https://hub.example/api/other") }.reason)
                assertEquals(1, count.get())
            }
        }

    @Test fun authIsScopedAndMaliciousLinkIsNotFollowedOrCached() =
        temporary { root ->
            val count = AtomicInteger()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor(
                        Interceptor { chain ->
                            count.incrementAndGet()
                            assertEquals("Bearer test-token", chain.request().header("Authorization"))
                            Response
                                .Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Link", "<https://evil.example/api/models>; rel=\"next\"")
                                .body("[]".toResponseBody())
                                .build()
                        },
                    ).build()
            DiscoveryHttp(
                root,
                "https://hub.example",
                "alias",
                DownloadCredentials { alias, origin ->
                    assertEquals("alias", alias)
                    assertEquals("https://hub.example:443", origin)
                    "test-token"
                },
                client,
            ).use { http ->
                assertFailsWith<DiscoveryException> { http.get("https://hub.example/api/models") }
                assertFails { http.get("https://evil.example/api/models") }
                assertEquals(1, count.get())
            }
        }

    @Test fun failedRefreshKeepsStaleCacheAcrossInstances() =
        temporary { root ->
            val url = "https://hub.example/api/models"
            val directory = AtomicDirectory(root)
            val key = sha256((url + "\n").toByteArray()) + ".json"
            val old = Wire.encode(DiscoveryReply("[]", null, 1))
            directory.locked { directory.write(key, old) }
            val client = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("offline") }.build()
            DiscoveryHttp(root, "https://hub.example", null, DownloadCredentials { _, _ -> null }, client).use { http ->
                val reply = http.get(url)
                assertTrue(reply.cached)
                assertEquals("NETWORK", reply.warning)
                assertEquals(1, reply.fetchedAt)
                assertContentEquals(old, directory.read(key))
            }
        }

    @Test fun largeTokenizerBytesAreBoundedAndDoNotEnterMetadataCache() =
        temporary { root ->
            val payload = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(payload.toResponseBody())
                            .build()
                    }.build()
            DiscoveryHttp(root, "https://hub.example", null, DownloadCredentials { _, _ -> null }, client).use { http ->
                val reply = http.get("https://hub.example/a/b/raw/commit/tokenizer.json", binary = true)
                assertContentEquals(payload, Base64.getDecoder().decode(reply.body))
                java.nio.file.Files
                    .list(root)
                    .use { paths -> assertEquals(0, paths.filter { it.toString().endsWith(".json") }.count()) }
                assertEquals("RESPONSE_TOO_LARGE", assertFailsWith<DiscoveryException> { http.get("https://hub.example/a/b/raw/commit/tokenizer.json") }.reason)
            }
        }
}
