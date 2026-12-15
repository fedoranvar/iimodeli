package org.dom.iimodeli.core

import kotlin.test.*

class DiscoveryPackagesTest {
    private fun repository(
        category: String = "llm",
        repo: String = "author/model",
        tags: List<String> = emptyList(),
    ) = DiscoveryRepository(DiscoveredModel("huggingface", repo, "author", null, "a".repeat(40), category, listOf("ru"), tags, "mit", 1, 2, null), "a".repeat(40))

    private fun file(
        path: String,
        quantization: String? = null,
        size: Long = 64,
    ) = DiscoveryFile(path, size, "b".repeat(64), "c".repeat(40), path.substringAfterLast('.').takeIf { it in setOf("onnx", "gguf", "safetensors") }, quantization)

    private fun files(vararg paths: String) = paths.map { file(it) }

    private val config = mapOf("config.json" to """{"model_type":"llama"}""", "tokenizer_config.json" to "{}")

    @Test fun singleGgufHasOneExplicitAllowlistAndNoRepositoryExtras() {
        val inventory = files("model.gguf", "LICENSE", "training.bin", "README.md", "config.json")
        val selected = DiscoveryPackages.resolve(repository(), inventory, mapOf("config.json" to "{}"))
        assertEquals(1, selected.size)
        assertEquals(listOf("LICENSE", "model.gguf"), selected.single().files.map { it.path })
        assertEquals(128, selected.single().sizeBytes)
        assertEquals(DiscoveryCompatibility.UNKNOWN, DiscoveryCompatibilityCheck.assess(repository(), selected.single().files).state)
    }

    @Test fun variantsAreSeparateAndShardSetsMustBeComplete() {
        val inventory = listOf(file("model.Q4_K_M.gguf", "Q4_K_M"), file("model.Q8_0-00001-of-00002.gguf", "Q8_0"), file("model.Q8_0-00002-of-00002.gguf", "Q8_0"))
        val options = DiscoveryPackages.resolve(repository(), inventory)
        assertEquals(2, options.size)
        assertEquals(setOf(1, 2), options.map { it.files.size }.toSet())
        assertEquals(1, DiscoveryPackages.resolve(repository(), inventory.dropLast(1)).size)
        assertTrue(DiscoveryPackages.resolve(repository(), inventory.drop(1).dropLast(1)).isEmpty())
    }

    @Test fun incompleteInventoryAdaptersAndVlmRequireManualSelection() {
        val inventory = files("model.gguf")
        assertTrue(DiscoveryPackages.resolve(repository(), inventory, complete = false).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(tags = listOf("lora")), inventory).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory + file("adapter_config.json")).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository("vlm"), inventory).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory + file("mmproj.gguf")).isEmpty())
    }

    @Test fun safetensorsIncludeTokenizerConfigTemplatesAndIndexedWeightsOnly() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "special_tokens_map.json", "chat_template.jinja", "model.safetensors.index.json", "model-00001-of-00002.safetensors", "model-00002-of-00002.safetensors", "optimizer.pt", "alternative.safetensors")
        val configs = config + ("model.safetensors.index.json" to """{"weight_map":{"a":"model-00001-of-00002.safetensors","b":"model-00002-of-00002.safetensors"}}""")
        val option = DiscoveryPackages.resolve(repository(), inventory, configs).single()
        assertEquals(8, option.files.size)
        assertTrue(option.files.any { it.path == "chat_template.jinja" })
        assertFalse(option.files.any { it.path in setOf("optimizer.pt", "alternative.safetensors") })
        assertTrue(DiscoveryPackages.resolve(repository(), inventory.filterNot { it.path == "model-00002-of-00002.safetensors" }, configs).isEmpty())
    }

    @Test fun unknownConfigRemoteCodeAndMissingTokenizerAreNeverGuessed() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "model.safetensors")
        assertTrue(DiscoveryPackages.resolve(repository(), inventory).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory, config + ("config.json" to """{"model_type":"novel"}""")).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory, config + ("config.json" to """{"model_type":"llama","auto_map":{}}""")).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory, config + ("tokenizer_config.json" to """{"auto_map":{}}""")).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository(), inventory.filterNot { it.path == "tokenizer.json" }, config).isEmpty())
    }

    @Test fun malformedOrUnsafeShardIndexCannotSelectOutsideFiles() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "model.safetensors.index.json", "model.safetensors", "../escape.safetensors")
        for (index in listOf("{}", "{", """{"weight_map":{"x":"../escape.safetensors"}}""", """{"weight_map":{"x":"https://evil.example/weights.safetensors"}}""")) {
            assertTrue(DiscoveryPackages.resolve(repository(), inventory, config + ("model.safetensors.index.json" to index)).isEmpty())
        }
    }

    @Test fun whisperPairsMatchingEncoderDecoderAndRequiredCompanions() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "preprocessor_config.json", "generation_config.json", "vocab.json", "merges.txt", "onnx/encoder_model_int8.onnx", "onnx/decoder_model_merged_int8.onnx", "onnx/decoder_model_merged_fp16.onnx")
        val configs = config + ("config.json" to """{"model_type":"whisper"}""")
        val option = DiscoveryPackages.resolve(repository("stt"), inventory, configs).single()
        assertEquals(9, option.files.size)
        assertFalse(option.files.any { it.path.endsWith("fp16.onnx") })
        assertTrue(DiscoveryPackages.resolve(repository("stt"), inventory.filterNot { it.path == "preprocessor_config.json" }, configs).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository("stt"), inventory.filterNot { it.path == "onnx/decoder_model_merged_int8.onnx" }, configs).isEmpty())
    }

    @Test fun knownEncoderAddsMatchingExternalDataWithoutOtherVariants() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "onnx/model.onnx", "onnx/model.onnx_data", "onnx/model_int8.onnx", "onnx/model_int8.onnx_data")
        val configs = config + ("config.json" to """{"model_type":"bert"}""")
        val options = DiscoveryPackages.resolve(repository("embeddings"), inventory, configs)
        assertEquals(2, options.size)
        assertTrue(options.all { it.files.size == 5 })
        assertTrue(DiscoveryPackages.resolve(repository("embeddings"), inventory + file("unknown.data"), configs).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository("embeddings"), inventory + file("modules.json"), configs).isEmpty())
    }

    @Test fun sileroHasCompactVariantsAndRejectsChangedExternalDataLayout() {
        val inventory = files("onnx/model.onnx", "onnx/model_int8.onnx", "onnx/model_q4.onnx", "README.md", "LICENSE")
        val repo = repository("vad", "onnx-community/silero-vad")
        assertEquals(3, DiscoveryPackages.resolve(repo, inventory).size)
        assertTrue(DiscoveryPackages.resolve(repo, inventory).all { it.files.size == 2 })
        assertTrue(DiscoveryPackages.resolve(repo, inventory + file("onnx/tensors.bin")).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository("vad", "unknown/silero-vad"), inventory).isEmpty())
    }

    @Test fun missingIntegritySizeAndUnsafePathsCannotEnableAutomaticDownload() {
        val repo = repository()
        val weight = file("model.gguf")
        assertTrue(DiscoveryPackages.resolve(repo, listOf(weight.copy(size = null))).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repo, listOf(weight.copy(size = 5_000_000, sha256 = null))).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repo, listOf(weight.copy(path = "../model.gguf"))).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repo, listOf(weight, weight)).isEmpty())
    }

    @Test fun changedSelectionHasDifferentIdentityAndNoCompatibilityClaim() {
        val first = DiscoveryPackages.resolve(repository(), files("model.gguf")).single()
        val second = DiscoveryPackages.resolve(repository(), files("model.gguf", "LICENSE")).single()
        assertNotEquals(first.id, second.id)
        assertEquals(DiscoveryCompatibility.UNKNOWN, DiscoveryCompatibilityCheck.assess(repository(), second.files).state)
    }

    @Test fun descriptionUsesPublishedTextAndSkipsFrontmatterAndCode() {
        assertEquals("Actual model description.", DiscoveryDescriptions.excerpt("---\nlanguage: ru\n---\n# Model\n```python\nprint('hidden')\n```\nActual **model** [description](https://example.com)."))
        assertNull(DiscoveryDescriptions.excerpt("# Model\n```\ncode\n```"))
    }

    @Test fun loaderReadsOnlyKnownConfigsAndBoundsPaginationWithoutFetchingWeights() {
        val inventory = files("config.json", "tokenizer_config.json", "tokenizer.json", "model.safetensors")
        val reads = mutableListOf<String>()
        var calls = 0
        var endless = false
        val provider =
            object : ModelDiscoveryProvider {
                override val id = "fixture"

                override fun search(
                    query: DiscoveryQuery,
                    page: String?,
                ): DiscoveryPage<DiscoveredModel> = error("not requested")

                override fun repository(
                    repo: String,
                    revision: String,
                ) = DiscoveryPage(listOf(this@DiscoveryPackagesTest.repository()))

                override fun files(
                    repo: String,
                    commit: String,
                    page: String?,
                ): DiscoveryPage<DiscoveryFile> {
                    calls++
                    return if (endless) {
                        DiscoveryPage(inventory, next = "more")
                    } else if (page == null) {
                        DiscoveryPage(inventory.take(2), next = "second")
                    } else {
                        DiscoveryPage(inventory.drop(2))
                    }
                }

                override fun configuration(
                    repo: String,
                    commit: String,
                    path: String,
                ): DiscoveryPage<String> {
                    reads += path
                    return DiscoveryPage(listOf(config.getValue(path)))
                }

                override fun readme(
                    repo: String,
                    commit: String,
                ): DiscoveryPage<String> = error("not requested")

                override fun revisions(repo: String): DiscoveryPage<DiscoveryRevision> = error("not requested")

                override fun importUrl(url: String): DiscoveryImport = error("not requested")

                override fun plan(
                    repository: DiscoveryRepository,
                    files: List<DiscoveryFile>,
                    category: String,
                ): DownloadPlan = error("weights must remain explicit")

                override fun close() {}
            }
        val result = DiscoveryPackages.load(provider, DiscoveryImport("author/model"))
        assertTrue(result.complete)
        assertEquals(1, result.variants.size)
        assertEquals(2, calls)
        assertEquals(setOf("config.json", "tokenizer_config.json"), reads.toSet())
        calls = 0
        reads.clear()
        endless = true
        val incomplete = DiscoveryPackages.load(provider, DiscoveryImport("author/model"))
        assertFalse(incomplete.complete)
        assertTrue(incomplete.variants.isEmpty())
        assertEquals(10, calls)
        assertTrue(reads.isEmpty())
    }

    @Test fun familiarModelTypeDoesNotAuthorizeUnknownSpeechOrVisionLayout() {
        val inventory = files("config.json", "tokenizer.json", "tokenizer_config.json", "model.safetensors")
        assertTrue(DiscoveryPackages.resolve(repository("tts"), inventory, config).isEmpty())
        assertTrue(DiscoveryPackages.resolve(repository("vad"), inventory, config).isEmpty())
        for (field in listOf("vision_config", "audio_config", "mm_vision_tower")) {
            assertTrue(DiscoveryPackages.resolve(repository(), inventory, config + ("config.json" to """{"model_type":"llama","$field":{}}""")).isEmpty())
        }
    }
}
