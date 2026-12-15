package org.dom.iimodeli.core

import kotlinx.serialization.json.*

/** A packaging recipe is not a runtime compatibility proof. Every choice keeps its exact file allowlist. */
data class DiscoveryPackage(
    val id: String,
    val family: String,
    val format: String,
    val quantization: String?,
    val files: List<DiscoveryFile>,
) {
    val sizeBytes: Long get() = files.sumOf { it.size!! }
}

data class DiscoveryPackageListing(
    val repository: DiscoveryRepository,
    val files: List<DiscoveryFile>,
    val variants: List<DiscoveryPackage>,
    val complete: Boolean,
    val next: String? = null,
    val warning: String? = null,
)

/** Only metadata/configuration is read. Weights remain in the existing explicit Download Engine workflow. */
object DiscoveryPackages {
    val configurationPaths = setOf("config.json", "tokenizer_config.json", "model.safetensors.index.json")
    private val decoderFamilies = setOf("llama", "qwen2", "qwen3", "mistral", "gemma", "gemma2", "phi3")
    private val encoderFamilies = setOf("bert", "roberta", "distilbert", "mpnet")
    private val tokenizerFiles = setOf("tokenizer.json", "tokenizer_config.json", "tokenizer.model", "spiece.model", "sentencepiece.bpe.model", "special_tokens_map.json", "added_tokens.json", "vocab.txt", "vocab.json", "merges.txt", "normalizer.json")
    private val optionalFiles = setOf("LICENSE", "LICENSE.txt", "LICENSE.md", "NOTICE", "NOTICE.txt", "generation_config.json", "chat_template.jinja", "sentence_bert_config.json", "config_sentence_transformers.json")

    fun load(
        provider: ModelDiscoveryProvider,
        target: DiscoveryImport,
    ): DiscoveryPackageListing {
        val repositoryPage = provider.repository(target.repo, target.revision)
        val repository = repositoryPage.items.single()
        val files = mutableListOf<DiscoveryFile>()
        var cursor: String? = null
        var warning = repositoryPage.warning
        var pages = 0
        do {
            val page = provider.files(target.repo, repository.commit, cursor)
            files += page.items
            warning = page.warning ?: warning
            cursor = page.next
            pages++
        } while (cursor != null && pages < 10 && files.size < 1000)
        val configurations = mutableMapOf<String, String>()
        // Read only three bounded, known JSON configurations, never arbitrary repo code or weight data.
        if (cursor == null) {
            for (path in configurationPaths.filter { name -> files.any { it.path == name } }) {
                try {
                    val page = provider.configuration(target.repo, repository.commit, path)
                    configurations[path] = page.items.single()
                    warning = page.warning ?: warning
                } catch (_: Exception) {
                    // An unavailable or malformed required config cannot authorize an automatic package.
                }
            }
        }
        return DiscoveryPackageListing(repository, files, resolve(repository, files, configurations, cursor == null), cursor == null, cursor, warning)
    }

    fun resolve(
        repository: DiscoveryRepository,
        files: List<DiscoveryFile>,
        configurations: Map<String, String> = emptyMap(),
        complete: Boolean = true,
    ): List<DiscoveryPackage> {
        if (!complete || repository.model.category !in ManifestValidation.categories || files.map { it.path }.distinct().size != files.size || files.any { it.path.endsWith("adapter_config.json") } || repository.model.tags.any { it.lowercase() in setOf("peft", "lora", "adapter", "adapters") }) return emptyList()
        val byPath = files.associateBy { it.path }

        fun parse(path: String): JsonObject? =
            configurations[path]?.let {
                runCatching {
                    JsonGuard(it).check()
                    Wire.json.parseToJsonElement(it).jsonObject
                }.getOrNull()
            }
        val config = parse("config.json")
        val tokenizerConfig = parse("tokenizer_config.json")
        if (config?.containsKey("auto_map") == true || tokenizerConfig?.containsKey("auto_map") == true) return emptyList()
        if (("config.json" in byPath && config == null) || ("tokenizer_config.json" in byPath && tokenizerConfig == null)) return emptyList()
        val options = mutableListOf<DiscoveryPackage>()

        fun add(
            family: String,
            format: String,
            quantization: String?,
            paths: Collection<String>,
        ) {
            val chosen = paths.distinct().sorted().map { byPath[it] ?: return }
            if (chosen.isEmpty() || chosen.size > 128 ||
                chosen.any { f ->
                    runCatching { ManifestValidation.path(f.path) }.isFailure || f.size == null || f.size !in 1..ManifestValidation.MAX_TOTAL_BYTES || (f.sha256 == null && (f.size > 4 * 1024 * 1024 || !Regex("[a-f0-9]{40}").matches(f.gitOid.orEmpty())))
                }
            ) {
                return
            }
            val normalized = chosen.map { it.path.lowercase() }
            if (normalized.distinct().size != normalized.size || normalized.any { path -> normalized.any { it.startsWith("$path/") } }) return
            if (chosen.filter { it.sha256 == null }.sumOf { it.size!! } > 8 * 1024 * 1024) return
            if (chosen.sumOf { it.size!! } > ManifestValidation.MAX_TOTAL_BYTES) return
            options += DiscoveryPackage(sha256(chosen.joinToString("\n") { it.path }.toByteArray()).take(24), family, format, quantization, chosen)
        }

        fun extras(): List<String> = optionalFiles.filter { it in byPath } + files.filter { it.path.startsWith("chat_templates/") && it.path.endsWith(".jinja") }.map { it.path }
        val multimodal = config?.keys?.any { it in setOf("vision_config", "audio_config", "mm_vision_tower", "vision_tower", "mm_projector_type") } == true || repository.model.category == "vlm" || repository.model.tags.any { it in setOf("image-text-to-text", "image-to-text", "vision", "multimodal") } || files.any { it.path.substringAfterLast('/').contains("mmproj", true) }
        if (!multimodal && repository.model.category in setOf("llm", "embeddings")) {
            val ggufs = files.filter { it.format == "gguf" && !it.path.contains("mmproj", true) }
            val shardPattern = Regex("^(.*)-(\\d{5})-of-(\\d{5})\\.gguf$", RegexOption.IGNORE_CASE)
            ggufs.filter { shardPattern.matchEntire(it.path) == null }.forEach { add("gguf", "GGUF", it.quantization, listOf(it.path) + extras()) }
            ggufs.mapNotNull { f -> shardPattern.matchEntire(f.path)?.let { it.groupValues[1] to it } }.groupBy { it.first }.values.forEach { group ->
                val total =
                    group
                        .first()
                        .second.groupValues[3]
                        .toInt()
                if (total in 1..128 && group.all { it.second.groupValues[3].toInt() == total } && group.map { it.second.groupValues[2].toInt() }.sorted() == (1..total).toList()) {
                    val paths = group.map { it.second.value }
                    add("gguf", "GGUF", byPath.getValue(paths.first()).quantization, paths + extras())
                }
            }
        }
        // Known inline Silero export. External tensor data of any kind makes this layout ambiguous.
        if (repository.model.repo == "onnx-community/silero-vad" && files.filter { it.path.startsWith("onnx/") }.all { it.path.endsWith(".onnx") }) {
            files.filter { Regex("onnx/model(?:_(?:fp16|int8|uint8|quantized|q4|q4f16|bnb4))?\\.onnx").matches(it.path) }.forEach {
                add("silero-vad", "ONNX", it.quantization ?: if (it.path.endsWith("model.onnx")) null else it.path.substringAfter("model_").substringBefore('.'), listOf(it.path) + extras())
            }
        }
        val family = (config?.get("model_type") as? JsonPrimitive)?.contentOrNull
        val tokenizers = tokenizerFiles.filter { it in byPath }
        val tokenizerPresent = "tokenizer_config.json" in tokenizers && ("tokenizer.json" in tokenizers || tokenizers.any { it in setOf("tokenizer.model", "spiece.model", "sentencepiece.bpe.model") } || ("vocab.json" in tokenizers && "merges.txt" in tokenizers))
        val textFamily = (family in decoderFamilies && repository.model.category in setOf("llm", "embeddings")) || (family in encoderFamilies && repository.model.category == "embeddings")
        val whisperFamily = family == "whisper" && repository.model.category == "stt"
        if (!multimodal && "modules.json" !in byPath && config != null && tokenizerPresent && (textFamily || whisperFamily)) {
            val base = listOf("config.json") + tokenizers + extras()

            fun withExternal(weights: List<DiscoveryFile>): List<String>? {
                val result = weights.map { it.path }.toMutableList()
                // Only the standard, unambiguous per-graph sidecar convention is resolved automatically.
                val sidecars = files.filter { it.path.contains(".onnx_data") || it.path.contains(".onnx.data") || it.path.endsWith(".data") }
                val graphs = files.filter { it.format == "onnx" }
                if (files.any { it.path.startsWith("onnx/") && it.format != "onnx" && it !in sidecars }) return null
                if (sidecars.any { side -> graphs.none { side.path == it.path + "_data" || side.path == it.path + ".data" } }) return null
                result += sidecars.filter { side -> weights.any { side.path == it.path + "_data" || side.path == it.path + ".data" } }.map { it.path }
                return result
            }

            fun marker(
                file: DiscoveryFile,
                prefix: String,
            ): String? =
                file.quantization ?: file.path
                    .substringAfterLast('/')
                    .substringBeforeLast('.')
                    .removePrefix(prefix)
                    .trimStart('_')
                    .takeIf { it.isNotBlank() }
            if (family in encoderFamilies && repository.model.category == "embeddings") {
                files.filter { Regex("onnx/model(?:_[a-zA-Z0-9]+)?\\.onnx").matches(it.path) }.forEach { weight ->
                    withExternal(listOf(weight))?.let { add(family!!, "ONNX", marker(weight, "model"), base + it) }
                }
            }
            if (family == "whisper" && listOf("preprocessor_config.json", "generation_config.json").all { it in byPath }) {
                files.filter { Regex("onnx/encoder_model(?:_[a-zA-Z0-9]+)?\\.onnx").matches(it.path) }.forEach { encoder ->
                    val suffix = encoder.path.removePrefix("onnx/encoder_model")
                    byPath["onnx/decoder_model_merged$suffix"]?.let { decoder ->
                        withExternal(listOf(encoder, decoder))?.let { add(family, "ONNX", marker(encoder, "encoder_model"), base + "preprocessor_config.json" + it) }
                    }
                }
            }
            if (family in decoderFamilies + encoderFamilies) {
                if ("model.safetensors" in byPath && "model.safetensors.index.json" !in byPath) add(family!!, "SafeTensors", null, base + "model.safetensors")
                val index = parse("model.safetensors.index.json")
                val weights = index?.get("weight_map") as? JsonObject
                if (!weights.isNullOrEmpty()) {
                    val paths = weights.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.distinct()
                    if (paths.size == weights.values.distinct().size && paths.all { it.endsWith(".safetensors") && it in byPath }) add(family!!, "SafeTensors", null, base + "model.safetensors.index.json" + paths)
                }
            }
        }
        return options.distinctBy { it.id }.sortedWith(compareBy({ it.format }, { it.quantization.orEmpty() }, { it.sizeBytes }))
    }
}

/** A short excerpt of actual published text; no model characteristics are generated. */
object DiscoveryDescriptions {
    fun excerpt(readme: String): String? {
        val text = readme.removePrefix("\uFEFF").let { if (it.startsWith("---\n")) it.substringAfter("\n---", "").trimStart() else it }
        var code = false
        return text
            .lineSequence()
            .filter { line ->
                if (line.trimStart().startsWith("```")) {
                    code = !code
                    false
                } else {
                    !code && line.isNotBlank() && !line.trimStart().startsWithAny("#", "<", "![", "[![", "|", "---")
                }
            }.take(3)
            .joinToString(" ")
            .replace(Regex("\\[([^]]+)]\\([^)]*\\)"), "$1")
            .replace("**", "")
            .trim()
            .take(360)
            .takeIf { it.isNotBlank() }
    }

    private fun String.startsWithAny(vararg prefixes: String) = prefixes.any(::startsWith)
}
